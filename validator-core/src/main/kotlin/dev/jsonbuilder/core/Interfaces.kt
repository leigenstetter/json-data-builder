package dev.jsonbuilder.core

import java.nio.file.Path

/**
 * Generic validator for a single JSON document.
 */
interface DocumentValidator {
    fun validate(jsonText: String): ValidationResult
}

/**
 * Generic completion provider for a JSON document at a 1-based line/column.
 */
interface DocumentCompletionProvider {
    fun complete(
        jsonText: String,
        line: Int,
        column: Int,
        docPath: Path? = null,
        openDocs: Map<Path, String> = emptyMap()
    ): List<String>
}

/**
 * Generic workspace-aware validator & completion factory used by the LSP server.
 */
interface WorkspaceValidator {
    fun validateDocument(docPath: Path?, text: String, openDocs: Map<Path, String>): List<Diagnostic>
    fun complete(docPath: Path?, text: String, line: Int, column: Int, openDocs: Map<Path, String>): List<String>
}

fun interface WorkspaceValidatorFactory {
    fun create(rootPath: Path): WorkspaceValidator
}
