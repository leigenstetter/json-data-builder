package dev.jsonbuilder.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class JsonValidatorTest {

    @TempDir
    lateinit var tempDir: Path

    private fun setupFixture(
        studentsPolicy: MissingPolicy = MissingPolicy.ERROR,
        enrollmentsPolicy: MissingPolicy = MissingPolicy.ERROR
    ): Triple<JsonValidator, CompletionProvider, Path> {
        val inputsDir = tempDir.resolve("inputs")
        val fstDir = tempDir.resolve("fst")
        Files.createDirectories(inputsDir)
        Files.createDirectories(fstDir)

        Files.writeString(
            inputsDir.resolve("students.json"),
            """
            [
              { "student_id": "S1001", "name": "Alice" },
              { "student_id": "S1002", "name": "Bob" },
              { "student_id": "S1003", "name": "Clara" }
            ]
            """.trimIndent()
        )
        Files.writeString(
            inputsDir.resolve("enrollments.json"),
            """
            [
              { "student_id": "S1001", "courses": ["CS-101", "CS-201", "MATH-101"] },
              { "student_id": "S1002", "courses": ["CS-101", "PHYS-101"] },
              { "student_id": "S1003", "courses": ["ENG-102"] }
            ]
            """.trimIndent()
        )

        FragmentBuilder.buildAll(inputsDir, fstDir)

        val schemaPath = Path.of("").toAbsolutePath().parent.resolve("schema/grade-assignment.schema.json")
        val policyPath = tempDir.resolve("fragments.policy.json")
        Files.writeString(
            policyPath,
            """
            {
              "fragments": {
                "students": { "fst": "students.fst", "on_missing": "${studentsPolicy.name.lowercase()}", "suggest_max_distance": 2 },
                "enrollments": { "fst": "enrollments.fst", "on_missing": "${enrollmentsPolicy.name.lowercase()}", "suggest_max_distance": 2 }
              }
            }
            """.trimIndent()
        )

        val studentsFst = FstIndex.load(fstDir.resolve("students.fst"))
        val enrollmentsFst = FstIndex.load(fstDir.resolve("enrollments.fst"))
        val validator = JsonValidator.fromPaths(schemaPath, policyPath, fstDir)
        val completion = CompletionProvider(studentsFst, enrollmentsFst)
        return Triple(validator, completion, fstDir)
    }

    @Test
    fun `valid input passes with zero diagnostics`() {
        val (validator, _, _) = setupFixture()
        val query = """
            {
              "semester": "2026-FALL",
              "grades": [
                { "student_id": "S1001", "course_id": "CS-101", "grade": "A" },
                { "student_id": "S1002", "course_id": "PHYS-101", "grade": "B+" }
              ]
            }
        """.trimIndent()

        val result = validator.validate(query)
        assertTrue(result.diagnostics.isEmpty(), "Expected no diagnostics, got: ${result.diagnostics}")
        assertFalse(result.hasErrors)
    }

    @Test
    fun `broken input reports unknown student, untaken course, and invalid grade with spans and suggestions`() {
        val (validator, _, _) = setupFixture()
        val query = """
            {
              "semester": "2026-FALL",
              "grades": [
                { "student_id": "S1009", "course_id": "CS-101", "grade": "A" },
                { "student_id": "S1001", "course_id": "CS-202", "grade": "A-" },
                { "student_id": "S1002", "course_id": "PHYS-101", "grade": "Z+" }
              ]
            }
        """.trimIndent()

        val result = validator.validate(query)
        assertTrue(result.hasErrors)

        val unknownStudent = result.diagnostics.first { it.code == "UNKNOWN_STUDENT" }
        assertEquals(4, unknownStudent.span.line)
        assertEquals("$.grades[0].student_id", unknownStudent.path)
        assertTrue(unknownStudent.suggestions.contains("S1001"))

        val courseNotTaken = result.diagnostics.first { it.code == "COURSE_NOT_TAKEN" }
        assertEquals(5, courseNotTaken.span.line)
        assertEquals("$.grades[1].course_id", courseNotTaken.path)
        assertTrue(courseNotTaken.suggestions.contains("CS-201"))

        val schemaError = result.diagnostics.first { it.code.startsWith("SCHEMA_") }
        assertEquals(6, schemaError.span.line)
        assertEquals("$.grades[2].grade", schemaError.path)
    }

    @Test
    fun `prune policy removes invalid enrollment entries and emits warnings`() {
        val (validator, _, _) = setupFixture(
            studentsPolicy = MissingPolicy.ERROR,
            enrollmentsPolicy = MissingPolicy.PRUNE
        )
        val query = """
            {
              "semester": "2026-FALL",
              "grades": [
                { "student_id": "S1001", "course_id": "CS-101", "grade": "A" },
                { "student_id": "S1001", "course_id": "CS-999", "grade": "B" }
              ]
            }
        """.trimIndent()

        val result = validator.validate(query)
        assertFalse(result.hasErrors)
        assertEquals(1, result.prunedCount)
        assertNotNull(result.prunedJson)
        assertTrue(result.prunedJson!!.contains("CS-101"))
        assertFalse(result.prunedJson!!.contains("CS-999"))
    }

    @Test
    fun `completion provider suggests students and scopes courses to enclosing student`() {
        val (_, completion, _) = setupFixture()
        val query = """
            {
              "semester": "2026-FALL",
              "grades": [
                {
                  "student_id": "S1001",
                  "course_id": "CS-"
                }
              ]
            }
        """.trimIndent()

        // Line 6 is:       "course_id": "CS-"
        val line6 = query.lines()[5]
        val colAfterCsDash = line6.indexOf("CS-") + 4 // 1-based cursor right after "CS-"
        val courseCompletions = completion.complete(query, line = 6, column = colAfterCsDash)
        assertEquals(listOf("CS-101", "CS-201"), courseCompletions)

        // Line 5 is:       "student_id": "S1001",
        val line5 = query.lines()[4]
        val colAfterS10 = line5.indexOf("S10") + 4
        val studentCompletions = completion.complete(query, line = 5, column = colAfterS10)
        assertEquals(listOf("S1001", "S1002", "S1003"), studentCompletions)
    }
}
