package dev.jsonbuilder.core

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import java.nio.file.Files
import java.nio.file.Path

/**
 * Validates the constant structure and types of a JSON data against the
 * JSON Schema, mapping schema errors back to source-file line/column spans.
 */
class ConstantSchemaValidator(schemaPath: Path) {
    private val mapper = jacksonObjectMapper()
    private val schema: JsonSchema

    init {
        val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
        val schemaText = Files.readString(schemaPath)
        schema = factory.getSchema(schemaText)
    }

    fun validate(jsonText: String, spanned: SpannedDocument): List<Diagnostic> {
        val node: JsonNode = mapper.readTree(jsonText)
        val messages = schema.validate(node)
        return messages.map { msg ->
            val path = msg.instanceLocation.toString().ifEmpty { "$" }
            val span = spanned.fieldSpans[path] ?: SourceSpan(1, 1)
            Diagnostic(
                path = path,
                span = span,
                severity = Severity.ERROR,
                code = "SCHEMA_${msg.type.uppercase()}",
                message = msg.message
            )
        }
    }
}
