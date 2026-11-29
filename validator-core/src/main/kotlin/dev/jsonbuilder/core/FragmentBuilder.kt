package dev.jsonbuilder.core

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Path

/**
 * Converts raw university JSON input files into compact Lucene FST indexes.
 */
object FragmentBuilder {
    private val mapper = jacksonObjectMapper()

    const val ENROLLMENT_SEPARATOR = "\u0000"

    fun buildAll(inputsDir: Path, fstOutDir: Path): BuildSummary {
        val studentsNode: JsonNode = mapper.readTree(inputsDir.resolve("students.json").toFile())
        val studentIds = studentsNode.mapNotNull { it.get("student_id")?.asText() }
        val studentsFstPath = fstOutDir.resolve("students.fst")
        FstIndex.buildAndSave(studentIds, studentsFstPath)

        val enrollmentsNode: JsonNode = mapper.readTree(inputsDir.resolve("enrollments.json").toFile())
        val courseIds = LinkedHashSet<String>()
        val enrollmentKeys = buildList {
            for (entry in enrollmentsNode) {
                val studentId = entry.get("student_id")?.asText() ?: continue
                val courses = entry.get("courses") ?: continue
                for (course in courses) {
                    val courseId = course.asText()
                    courseIds.add(courseId)
                    add("$studentId$ENROLLMENT_SEPARATOR$courseId")
                }
            }
        }
        val enrollmentsFstPath = fstOutDir.resolve("enrollments.fst")
        FstIndex.buildAndSave(enrollmentKeys, enrollmentsFstPath)

        val coursesFstPath = fstOutDir.resolve("courses.fst")
        FstIndex.buildAndSave(courseIds, coursesFstPath)

        return BuildSummary(
            studentCount = studentIds.distinct().size,
            courseCount = courseIds.size,
            enrollmentCount = enrollmentKeys.distinct().size,
            studentsFst = studentsFstPath,
            coursesFst = coursesFstPath,
            enrollmentsFst = enrollmentsFstPath
        )
    }

    data class BuildSummary(
        val studentCount: Int,
        val courseCount: Int,
        val enrollmentCount: Int,
        val studentsFst: Path,
        val coursesFst: Path,
        val enrollmentsFst: Path
    )
}
