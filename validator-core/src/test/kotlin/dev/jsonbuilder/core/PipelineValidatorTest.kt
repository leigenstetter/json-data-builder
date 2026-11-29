package dev.jsonbuilder.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class PipelineValidatorTest {

    @TempDir
    lateinit var tempDir: Path

    private fun createTestPipeline(): Pair<PipelineValidator, Path> {
        val inputsDir = tempDir.resolve("inputs")
        val fstDir = tempDir.resolve("fst")
        val pipeDir = tempDir.resolve("pipeline")
        Files.createDirectories(inputsDir)
        Files.createDirectories(fstDir)
        Files.createDirectories(pipeDir)

        Files.writeString(
            inputsDir.resolve("students.json"),
            """[{ "student_id": "S1001", "name": "Alice" }]"""
        )
        Files.writeString(
            inputsDir.resolve("enrollments.json"),
            """[{ "student_id": "S1001", "courses": ["CS-101"] }]"""
        )
        FragmentBuilder.buildAll(inputsDir, fstDir)

        val repoRoot = Path.of("").toAbsolutePath().parent
        val schemaDir = repoRoot.resolve("schema")
        val policyPath = schemaDir.resolve("fragments.policy.json")

        val pipelineJson = pipeDir.resolve("pipeline.json")
        Files.writeString(
            pipelineJson,
            """
            {
              "steps": {
                "register_students": {
                  "kind": "REGISTER_STUDENTS",
                  "file": "01a-register-students.json",
                  "schema": "${schemaDir.resolve("register-students.schema.json").toString().replace("\\", "\\\\")}",
                  "depends_on": []
                },
                "create_courses": {
                  "kind": "CREATE_COURSES",
                  "file": "01b-create-courses.json",
                  "schema": "${schemaDir.resolve("create-courses.schema.json").toString().replace("\\", "\\\\")}",
                  "depends_on": []
                },
                "assign_courses": {
                  "kind": "ASSIGN_COURSES",
                  "file": "02-assign-courses.json",
                  "schema": "${schemaDir.resolve("assign-courses.schema.json").toString().replace("\\", "\\\\")}",
                  "depends_on": ["register_students", "create_courses"]
                },
                "assign_grades": {
                  "kind": "ASSIGN_GRADES",
                  "file": "03-assign-grades.json",
                  "schema": "${schemaDir.resolve("grade-assignment.schema.json").toString().replace("\\", "\\\\")}",
                  "depends_on": ["assign_courses"]
                }
              }
            }
            """.trimIndent()
        )

        Files.writeString(
            pipeDir.resolve("01a-register-students.json"),
            """{ "students": [{ "student_id": "S9001", "name": "Maya Lin" }] }"""
        )
        Files.writeString(
            pipeDir.resolve("01b-create-courses.json"),
            """{ "courses": [{ "course_id": "CS-401", "title": "Distributed Systems" }] }"""
        )
        Files.writeString(
            pipeDir.resolve("02-assign-courses.json"),
            """
            {
              "assignments": [
                { "student_id": "S9001", "course_id": "CS-401" },
                { "student_id": "S1001", "course_id": "CS-401" }
              ]
            }
            """.trimIndent()
        )
        Files.writeString(
            pipeDir.resolve("03-assign-grades.json"),
            """
            {
              "semester": "2026-FALL",
              "grades": [
                { "student_id": "S9001", "course_id": "CS-401", "grade": "A" },
                { "student_id": "S1001", "course_id": "CS-401", "grade": "B+" }
              ]
            }
            """.trimIndent()
        )

        val validator = PipelineValidator.fromPath(pipelineJson, policyPath, listOf(fstDir))
        return validator to pipeDir
    }

    @Test
    fun `valid multi-step pipeline passes with zero diagnostics`() {
        val (validator, _) = createTestPipeline()
        val result = validator.validate()

        assertFalse(result.hasErrors, "Unexpected errors: ${result.diagnosticsByFile}")
        assertEquals(
            listOf("create_courses", "register_students", "assign_courses", "assign_grades"),
            result.stepOrder
        )
    }

    @Test
    fun `removing student from step 1a cascades errors into step 2 and step 3`() {
        val (validator, pipeDir) = createTestPipeline()
        val step1a = pipeDir.resolve("01a-register-students.json")
        val step2 = pipeDir.resolve("02-assign-courses.json")
        val step3 = pipeDir.resolve("03-assign-grades.json")

        val result = validator.validate(
            overrides = mapOf(
                step1a to """{ "students": [{ "student_id": "S9002", "name": "Other" }] }"""
            )
        )

        assertTrue(result.hasErrors)
        assertTrue(result.diagnosticsByFile[step2]!!.any { it.code == "UNKNOWN_STUDENT" })
        assertTrue(result.diagnosticsByFile[step3]!!.any { it.code == "UNKNOWN_STUDENT" })
    }

    @Test
    fun `removing course from step 1b cascades errors into step 2 and step 3`() {
        val (validator, pipeDir) = createTestPipeline()
        val step1b = pipeDir.resolve("01b-create-courses.json")
        val step2 = pipeDir.resolve("02-assign-courses.json")
        val step3 = pipeDir.resolve("03-assign-grades.json")

        val result = validator.validate(
            overrides = mapOf(
                step1b to """{ "courses": [{ "course_id": "BIO-101", "title": "Biology" }] }"""
            )
        )

        assertTrue(result.hasErrors)
        assertTrue(result.diagnosticsByFile[step2]!!.any { it.code == "UNKNOWN_COURSE" })
        assertTrue(result.diagnosticsByFile[step3]!!.any { it.code == "COURSE_NOT_TAKEN" })
    }

    @Test
    fun `newly registered student S123 from step 1a is suggested in step 2 completions`() {
        val (validator, pipeDir) = createTestPipeline()
        val step1a = pipeDir.resolve("01a-register-students.json")
        val step2 = pipeDir.resolve("02-assign-courses.json")
        val step2Text = """
            {
              "assignments": [
                { "student_id": "S1", "course_id": "CS-401" }
              ]
            }
        """.trimIndent()

        val result = validator.validate(
            overrides = mapOf(
                step1a to """{ "students": [{ "student_id": "S123", "name": "Test" }] }""",
                step2 to step2Text
            )
        )

        val lookups = result.lookupsByFile[step2]!!
        val provider = CompletionProvider()
        val line3 = step2Text.lines()[2]
        val col = line3.indexOf("\"S1") + 4
        val suggestions = provider.completeWithLookups(
            jsonText = step2Text,
            line = 3,
            column = col,
            students = lookups.students,
            courses = lookups.courses,
            enrollments = lookups.enrollments
        )
        assertTrue(suggestions.contains("S123"), "Expected S123 in suggestions, got: $suggestions")
        assertTrue(suggestions.contains("S1001"), "Expected base FST S1001 in suggestions, got: $suggestions")
    }
}
