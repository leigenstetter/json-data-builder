package dev.jsonbuilder.core

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonParseException
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import java.io.IOException

data class SpannedValue(
    val value: String,
    val span: SourceSpan
)

data class SpannedGradeEntry(
    val index: Int,
    val entrySpan: SourceSpan,
    val studentId: SpannedValue? = null,
    val courseId: SpannedValue? = null,
    val grade: SpannedValue? = null
)

data class SpannedDocument(
    val university: SpannedValue? = null,
    val semester: SpannedValue? = null,
    val grades: List<SpannedGradeEntry> = emptyList(),
    val fieldSpans: Map<String, SourceSpan> = emptyMap()
)

sealed class ParseOutcome {
    data class Success(val document: SpannedDocument) : ParseOutcome()
    data class SyntaxError(val diagnostic: Diagnostic) : ParseOutcome()
}

/**
 * Parses a JSON document while recording exact 1-based line/column spans
 * for every field and value so diagnostics map directly back to the source file.
 */
object JsonSpanParser {
    private val factory = JsonFactory()

    fun parse(jsonText: String): ParseOutcome {
        return try {
            factory.createParser(jsonText).use { parser ->
                val fieldSpans = LinkedHashMap<String, SourceSpan>()
                var university: SpannedValue? = null
                var semester: SpannedValue? = null
                val grades = ArrayList<SpannedGradeEntry>()

                if (parser.nextToken() != JsonToken.START_OBJECT) {
                    val loc = parser.currentLocation()
                    return ParseOutcome.SyntaxError(
                        Diagnostic(
                            path = "$",
                            span = SourceSpan(loc.lineNr.coerceAtLeast(1), loc.columnNr.coerceAtLeast(1)),
                            severity = Severity.ERROR,
                            code = "SYNTAX_ERROR",
                            message = "Root JSON value must be an object"
                        )
                    )
                }

                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    val fieldName = parser.currentName() ?: continue
                    val valueToken = parser.nextToken() ?: break
                    when (fieldName) {
                        "university" -> {
                            val span = tokenSpan(parser)
                            fieldSpans["$.university"] = span
                            if (valueToken == JsonToken.VALUE_STRING) {
                                university = SpannedValue(parser.text, span)
                            }
                        }

                        "semester" -> {
                            val span = tokenSpan(parser)
                            fieldSpans["$.semester"] = span
                            if (valueToken == JsonToken.VALUE_STRING) {
                                semester = SpannedValue(parser.text, span)
                            }
                        }

                        "grades" -> {
                            fieldSpans["$.grades"] = tokenSpan(parser)
                            if (valueToken == JsonToken.START_ARRAY) {
                                var index = 0
                                while (parser.nextToken() != JsonToken.END_ARRAY) {
                                    if (parser.currentToken() == JsonToken.START_OBJECT) {
                                        grades.add(parseGradeEntry(parser, index, fieldSpans))
                                        index++
                                    } else {
                                        parser.skipChildren()
                                    }
                                }
                            } else {
                                parser.skipChildren()
                            }
                        }

                        else -> parser.skipChildren()
                    }
                }

                ParseOutcome.Success(
                    SpannedDocument(
                        university = university,
                        semester = semester,
                        grades = grades,
                        fieldSpans = fieldSpans
                    )
                )
            }
        } catch (e: JsonParseException) {
            val loc = e.location
            val line = (loc?.lineNr ?: 1).coerceAtLeast(1)
            val col = (loc?.columnNr ?: 1).coerceAtLeast(1)
            ParseOutcome.SyntaxError(
                Diagnostic(
                    path = "$",
                    span = SourceSpan(line, col, line, col + 1),
                    severity = Severity.ERROR,
                    code = "SYNTAX_ERROR",
                    message = e.originalMessage ?: "Invalid JSON syntax"
                )
            )
        } catch (e: IOException) {
            ParseOutcome.SyntaxError(
                Diagnostic(
                    path = "$",
                    span = SourceSpan(1, 1),
                    severity = Severity.ERROR,
                    code = "SYNTAX_ERROR",
                    message = e.message ?: "Failed to read JSON"
                )
            )
        }
    }

    private fun parseGradeEntry(
        parser: JsonParser,
        index: Int,
        fieldSpans: MutableMap<String, SourceSpan>
    ): SpannedGradeEntry {
        val startLoc = parser.currentTokenLocation()
        var studentId: SpannedValue? = null
        var courseId: SpannedValue? = null
        var grade: SpannedValue? = null
        val prefix = "$.grades[$index]"

        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName() ?: continue
            val tok = parser.nextToken() ?: break
            val span = tokenSpan(parser)
            fieldSpans["$prefix.$field"] = span
            when (field) {
                "student_id" -> if (tok == JsonToken.VALUE_STRING) studentId = SpannedValue(parser.text, span)
                "course_id" -> if (tok == JsonToken.VALUE_STRING) courseId = SpannedValue(parser.text, span)
                "grade" -> if (tok == JsonToken.VALUE_STRING) grade = SpannedValue(parser.text, span)
                else -> parser.skipChildren()
            }
        }

        val endLoc = parser.currentLocation()
        val entrySpan = SourceSpan(
            line = startLoc.lineNr.coerceAtLeast(1),
            column = startLoc.columnNr.coerceAtLeast(1),
            endLine = endLoc.lineNr.coerceAtLeast(1),
            endColumn = endLoc.columnNr.coerceAtLeast(1)
        )
        fieldSpans[prefix] = entrySpan

        return SpannedGradeEntry(
            index = index,
            entrySpan = entrySpan,
            studentId = studentId,
            courseId = courseId,
            grade = grade
        )
    }

    private fun tokenSpan(parser: JsonParser): SourceSpan {
        val start = parser.currentTokenLocation()
        val end = parser.currentLocation()
        val startLine = start.lineNr.coerceAtLeast(1)
        val startCol = start.columnNr.coerceAtLeast(1)
        val endLine = end.lineNr.coerceAtLeast(startLine)
        val endCol = end.columnNr.coerceAtLeast(startCol + 1)
        return SourceSpan(startLine, startCol, endLine, endCol)
    }
}
