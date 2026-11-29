package dev.jsonbuilder.university

import dev.jsonbuilder.core.CompletionProvider
import dev.jsonbuilder.core.FstFragmentStore
import dev.jsonbuilder.core.JsonValidator
import dev.jsonbuilder.core.PipelineValidator
import dev.jsonbuilder.core.Diagnostic
import dev.jsonbuilder.core.WorkspaceValidator
import dev.jsonbuilder.core.WorkspaceValidatorFactory
import dev.jsonbuilder.lsp.launchLspServer
import java.nio.file.Path

fun main() {
    launchLspServer(UniversityWorkspaceFactory())
}

class UniversityWorkspaceFactory : WorkspaceValidatorFactory {
    override fun create(rootPath: Path): WorkspaceValidator {
        val schemaPath = rootPath.resolve("schema/grade-assignment.schema.json")
        val policyPath = rootPath.resolve("schema/fragments.policy.json")
        val fstSearchDirs = listOf(rootPath.resolve("data/fst"))

        val store = FstFragmentStore(
            searchDirs = fstSearchDirs
        )

        val jsonValidator = if (schemaPath.toFile().exists() && policyPath.toFile().exists()) {
            JsonValidator.fromPaths(schemaPath, policyPath, fstSearchDirs.first())
        } else {
            null
        }

        val pipelinePath = rootPath.resolve("pipeline/pipeline.json")
        val pipelineValidator = if (pipelinePath.toFile().exists()) {
            PipelineValidator.fromPath(pipelinePath, policyPath, fstSearchDirs)
        } else {
            null
        }

        val completionProvider = CompletionProvider(fragmentStore = store)

        return object : WorkspaceValidator {
            override fun validateDocument(
                docPath: Path?,
                text: String,
                openDocs: Map<Path, String>
            ): List<Diagnostic> {
                if (pipelineValidator != null && docPath != null && docPath in pipelineValidator.stepFilePaths()) {
                    return pipelineValidator.validate(openDocs).diagnosticsByFile[docPath].orEmpty()
                }
                return jsonValidator?.validate(text)?.diagnostics.orEmpty()
            }

            override fun complete(
                docPath: Path?,
                text: String,
                line: Int,
                column: Int,
                openDocs: Map<Path, String>
            ): List<String> {
                if (pipelineValidator != null && docPath != null && docPath in pipelineValidator.stepFilePaths()) {
                    val lookups = pipelineValidator.validate(openDocs).lookupsByFile[docPath]
                    val lookupMap = if (lookups != null) {
                        mapOf(
                            "students" to lookups.students,
                            "courses" to lookups.courses,
                            "enrollments" to lookups.enrollments
                        )
                    } else {
                        emptyMap()
                    }
                    return completionProvider.completeWithLookups(text, line, column, lookupMap)
                }
                return completionProvider.complete(text, line, column)
            }
        }
    }
}
