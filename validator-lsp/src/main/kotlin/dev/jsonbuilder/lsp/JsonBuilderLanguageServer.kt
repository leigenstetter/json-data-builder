package dev.jsonbuilder.lsp

import dev.jsonbuilder.core.Diagnostic as CoreDiagnostic
import dev.jsonbuilder.core.Severity
import dev.jsonbuilder.core.WorkspaceValidator
import dev.jsonbuilder.core.WorkspaceValidatorFactory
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
 * Generic LSP server for JSON Data Builder.
 * Delegates validation and completion to the supplied [WorkspaceValidatorFactory].
 */
class JsonBuilderLanguageServer(
    private val validatorFactory: WorkspaceValidatorFactory
) : LanguageServer, LanguageClientAware {

    private var client: LanguageClient? = null
    private val documents = ConcurrentHashMap<String, String>()
    private var workspaceValidator: WorkspaceValidator? = null

    override fun connect(client: LanguageClient) {
        this.client = client
    }

    override fun initialize(params: InitializeParams): CompletableFuture<InitializeResult> {
        val rootUri = params.workspaceFolders?.firstOrNull()?.uri ?: params.rootUri
        val rootPath = rootUri?.let { runCatching { Path.of(URI(it)) }.getOrNull() }
            ?: Path.of("").toAbsolutePath()

        workspaceValidator = validatorFactory.create(rootPath)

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
            documents[uri] = params.textDocument.text
            publishDiagnostics(uri, params.textDocument.text)
        }

        override fun didChange(params: DidChangeTextDocumentParams) {
            val uri = params.textDocument.uri
            val text = params.contentChanges.lastOrNull()?.text ?: return
            documents[uri] = text
            publishDiagnostics(uri, text)
        }

        override fun didClose(params: DidCloseTextDocumentParams) {
            val uri = params.textDocument.uri
            documents.remove(uri)
            client?.publishDiagnostics(PublishDiagnosticsParams(uri, emptyList()))
        }

        override fun didSave(params: DidSaveTextDocumentParams) {
            val uri = params.textDocument.uri
            val text = documents[uri] ?: return
            publishDiagnostics(uri, text)
        }

        override fun completion(params: CompletionParams): CompletableFuture<Either<List<CompletionItem>, CompletionList>> {
            val uri = params.textDocument.uri
            val text = documents[uri] ?: return CompletableFuture.completedFuture(Either.forLeft(emptyList()))
            val validator = workspaceValidator ?: return CompletableFuture.completedFuture(Either.forLeft(emptyList()))

            val line = params.position.line + 1
            val col = params.position.character + 1
            val docPath = runCatching { Path.of(URI(uri)).toAbsolutePath().normalize() }.getOrNull()
            val openDocs = documents.mapNotNull { (docUri, docText) ->
                runCatching { Path.of(URI(docUri)).toAbsolutePath().normalize() to docText }.getOrNull()
            }.toMap()

            val items = validator.complete(docPath, text, line, col, openDocs).map { candidate ->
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
        val validator = workspaceValidator ?: return
        val docPath = runCatching { Path.of(URI(uri)).toAbsolutePath().normalize() }.getOrNull()
        val openDocs = documents.mapNotNull { (docUri, docText) ->
            runCatching { Path.of(URI(docUri)).toAbsolutePath().normalize() to docText }.getOrNull()
        }.toMap()

        val diags = validator.validateDocument(docPath, text, openDocs).map { it.toLspDiagnostic() }
        client?.publishDiagnostics(PublishDiagnosticsParams(uri, diags))
    }

    private fun CoreDiagnostic.toLspDiagnostic(): Diagnostic {
        val startPos = Position((span.line - 1).coerceAtLeast(0), (span.column - 1).coerceAtLeast(0))
        val endPos = Position((span.endLine - 1).coerceAtLeast(0), (span.endColumn - 1).coerceAtLeast(0))
        return Diagnostic(
            Range(startPos, endPos),
            message,
            when (severity) {
                Severity.ERROR -> DiagnosticSeverity.Error
                Severity.WARNING -> DiagnosticSeverity.Warning
            },
            "json-builder"
        )
    }
}
