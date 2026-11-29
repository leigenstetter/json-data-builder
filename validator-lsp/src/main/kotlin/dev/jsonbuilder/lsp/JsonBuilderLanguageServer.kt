package dev.jsonbuilder.lsp

import dev.jsonbuilder.core.CompletionProvider
import dev.jsonbuilder.core.ConstantSchemaValidator
import dev.jsonbuilder.core.FstFragmentStore
import dev.jsonbuilder.core.PipelineValidator
import dev.jsonbuilder.core.PolicyConfig
import dev.jsonbuilder.core.JsonValidator
import dev.jsonbuilder.core.Severity
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.CompletionList
import org.eclipse.lsp4j.CompletionOptions
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.DidChangeConfigurationParams
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DidSaveTextDocumentParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.ServerCapabilities
import org.eclipse.lsp4j.TextDocumentSyncKind
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.services.LanguageClient
import org.eclipse.lsp4j.services.LanguageClientAware
import org.eclipse.lsp4j.services.LanguageServer
import org.eclipse.lsp4j.services.TextDocumentService
import org.eclipse.lsp4j.services.WorkspaceService
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * Thin Eclipse lsp4j Language Server wrapping the IDE-independent validator-core.
 * Publishes live diagnostics and FST-backed completions for JSON files.
 */
class JsonBuilderLanguageServer : LanguageServer, LanguageClientAware {

    private var client: LanguageClient? = null
    private val documents = ConcurrentHashMap<String, String>()
    private var validator: JsonValidator? = null
    private var pipelineValidator: PipelineValidator? = null
    private var completionProvider: CompletionProvider? = null

    override fun connect(client: LanguageClient) {
        this.client = client
    }

    override fun initialize(params: InitializeParams): CompletableFuture<InitializeResult> {
        val rootPath = params.workspaceFolders?.firstOrNull()?.uri?.let { Path.of(URI(it)) }
            ?: Path.of("").toAbsolutePath()

        val schemaPath = rootPath.resolve("schema/grade-assignment.schema.json")
        val policyPath = rootPath.resolve("schema/fragments.policy.json")
        val fstSearchDirs = listOf(
            rootPath.resolve("data/fst")
        )

        val mapper = jacksonObjectMapper()
        val policyConfig = if (policyPath.toFile().exists()) {
            mapper.readValue(policyPath.toFile(), PolicyConfig::class.java)
        } else {
            PolicyConfig()
        }
        val store = FstFragmentStore(
            searchDirs = fstSearchDirs,
            studentsFileName = policyConfig.fragments["students"]?.fst ?: "students.fst",
            enrollmentsFileName = policyConfig.fragments["enrollments"]?.fst ?: "enrollments.fst"
        )

        if (schemaPath.toFile().exists()) {
            validator = JsonValidator(
                schemaValidator = ConstantSchemaValidator(schemaPath),
                policyConfig = policyConfig,
                fragmentStore = store
            )
        }
        val pipelinePath = rootPath.resolve("pipeline/pipeline.json")
        if (pipelinePath.toFile().exists()) {
            pipelineValidator = PipelineValidator.fromPath(pipelinePath, policyPath, fstSearchDirs)
        }
        completionProvider = CompletionProvider(fragmentStore = store)

        val capabilities = ServerCapabilities().apply {
            textDocumentSync = Either.forLeft(TextDocumentSyncKind.Full)
            completionProvider = CompletionOptions(false, listOf("\"", "-", "0", "1", "2", "3", "4", "5", "6", "7", "8", "9"))
        }
        return CompletableFuture.completedFuture(InitializeResult(capabilities))
    }

    override fun shutdown(): CompletableFuture<Any> = CompletableFuture.completedFuture(null)

    override fun exit() {}

    override fun getTextDocumentService(): TextDocumentService = object : TextDocumentService {
        override fun didOpen(params: DidOpenTextDocumentParams) {
            val uri = params.textDocument.uri
            val text = params.textDocument.text
            documents[uri] = text
            publishDiagnostics(uri, text)
        }

        override fun didChange(params: DidChangeTextDocumentParams) {
            val uri = params.textDocument.uri
            val text = params.contentChanges.lastOrNull()?.text ?: return
            documents[uri] = text
            publishDiagnostics(uri, text)
        }

        override fun didClose(params: DidCloseTextDocumentParams) {
            documents.remove(params.textDocument.uri)
        }

        override fun didSave(params: DidSaveTextDocumentParams) {
            val uri = params.textDocument.uri
            val text = params.text ?: documents[uri] ?: return
            publishDiagnostics(uri, text)
        }

        override fun completion(params: CompletionParams): CompletableFuture<Either<List<CompletionItem>, CompletionList>> {
            val uri = params.textDocument.uri
            val text = documents[uri] ?: return CompletableFuture.completedFuture(Either.forLeft(emptyList()))
            val provider = completionProvider ?: return CompletableFuture.completedFuture(Either.forLeft(emptyList()))

            val line = params.position.line + 1
            val col = params.position.character + 1

            val pv = pipelineValidator
            val docPath = runCatching { Path.of(URI(uri)).toAbsolutePath().normalize() }.getOrNull()
            val candidates = if (pv != null && docPath != null && docPath in pv.stepFilePaths()) {
                val overrides = documents.mapNotNull { (docUri, docText) ->
                    runCatching { Path.of(URI(docUri)).toAbsolutePath().normalize() to docText }.getOrNull()
                }.toMap()
                val res = pv.validate(overrides)
                val lookups = res.lookupsByFile[docPath]
                provider.completeWithLookups(
                    jsonText = text,
                    line = line,
                    column = col,
                    students = lookups?.students,
                    courses = lookups?.courses,
                    enrollments = lookups?.enrollments
                )
            } else {
                provider.complete(text, line, col)
            }

            val items = candidates.map { candidate ->
                CompletionItem(candidate).apply {
                    kind = CompletionItemKind.Value
                }
            }
            return CompletableFuture.completedFuture(Either.forLeft(items))
        }
    }

    override fun getWorkspaceService(): WorkspaceService = object : WorkspaceService {
        override fun didChangeConfiguration(params: DidChangeConfigurationParams) {}
        override fun didChangeWatchedFiles(params: DidChangeWatchedFilesParams) {}
    }

    private fun publishDiagnostics(uri: String, text: String) {
        val pv = pipelineValidator
        val docPath = runCatching { Path.of(URI(uri)).toAbsolutePath().normalize() }.getOrNull()
        if (pv != null && docPath != null && docPath in pv.stepFilePaths()) {
            val overrides = documents.mapNotNull { (docUri, docText) ->
                runCatching { Path.of(URI(docUri)).toAbsolutePath().normalize() to docText }.getOrNull()
            }.toMap()
            val result = pv.validate(overrides)
            for ((stepPath, diags) in result.diagnosticsByFile) {
                client?.publishDiagnostics(PublishDiagnosticsParams(stepPath.toUri().toString(), toLspDiagnostics(diags)))
            }
            return
        }

        val currentValidator = validator ?: return
        val result = currentValidator.validate(text)
        client?.publishDiagnostics(PublishDiagnosticsParams(uri, toLspDiagnostics(result.diagnostics)))
    }

    private fun toLspDiagnostics(diagnostics: List<dev.jsonbuilder.core.Diagnostic>): List<Diagnostic> {
        return diagnostics.map { d ->
            val start = Position((d.span.line - 1).coerceAtLeast(0), (d.span.column - 1).coerceAtLeast(0))
            val end = Position((d.span.endLine - 1).coerceAtLeast(start.line), (d.span.endColumn - 1).coerceAtLeast(start.character + 1))
            val suggestionSuffix = if (d.suggestions.isNotEmpty()) {
                " | Did you mean: ${d.suggestions.joinToString(", ")}"
            } else {
                ""
            }
            Diagnostic(
                Range(start, end),
                "${d.message}$suggestionSuffix",
                if (d.severity == Severity.ERROR) DiagnosticSeverity.Error else DiagnosticSeverity.Warning,
                "json-data-builder",
                d.code
            )
        }
    }
}
