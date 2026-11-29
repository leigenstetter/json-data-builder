package dev.jsonbuilder.core

/**
 * Provides IDE-agnostic autocomplete candidates from FST indexes / LayeredFragments
 * and the constant grade enum based on the cursor's 1-based line and column.
 */
class CompletionProvider(
    private val fragmentStore: FstFragmentStore? = null,
    private val defaultStudentsFst: FstIndex? = null,
    private val defaultEnrollmentsFst: FstIndex? = null
) {
    constructor(studentsFst: FstIndex, enrollmentsFst: FstIndex) : this(
        fragmentStore = null,
        defaultStudentsFst = studentsFst,
        defaultEnrollmentsFst = enrollmentsFst
    )

    private val fieldRegex = Regex("\"([a-zA-Z0-9_]+)\"\\s*:\\s*\"([^\"]*)$")
    private val studentInBlockRegex = Regex("\"student_id\"\\s*:\\s*\"([^\"]+)\"")
    private val universityRegex = Regex("\"university\"\\s*:\\s*\"([^\"]+)\"")

    fun complete(jsonText: String, line: Int, column: Int): List<String> {
        val universityId = universityRegex.find(jsonText)?.groupValues?.get(1)
        val lookups: Map<String, FragmentLookup?> = if (fragmentStore != null) {
            fragmentStore.resolveAll(universityId)
        } else {
            mapOf(
                "students" to defaultStudentsFst,
                "enrollments" to defaultEnrollmentsFst
            )
        }
        return completeWithLookups(jsonText, line, column, lookups)
    }

    fun completeWithLookups(
        jsonText: String,
        line: Int,
        column: Int,
        students: FragmentLookup?,
        courses: FragmentLookup?,
        enrollments: FragmentLookup?
    ): List<String> = completeWithLookups(
        jsonText = jsonText,
        line = line,
        column = column,
        lookups = mapOf(
            "students" to students,
            "courses" to courses,
            "enrollments" to enrollments
        )
    )

    fun completeWithLookups(
        jsonText: String,
        line: Int,
        column: Int,
        lookups: Map<String, FragmentLookup?>
    ): List<String> {
        val students = lookups["students"]
        val courses = lookups["courses"]
        val enrollments = lookups["enrollments"]
        val lines = jsonText.lines()
        if (line < 1 || line > lines.size) return emptyList()
        val currentLine = lines[line - 1]
        val colClamped = (column - 1).coerceIn(0, currentLine.length)
        val beforeCursor = currentLine.substring(0, colClamped)

        val match = fieldRegex.find(beforeCursor) ?: return emptyList()
        val fieldName = match.groupValues[1]
        val prefix = match.groupValues[2]

        return when (fieldName) {
            "university" -> fragmentStore?.listUniversities(prefix, limit = 25) ?: emptyList()
            "grade" -> VALID_GRADES.filter { it.startsWith(prefix, ignoreCase = true) }
            "student_id" -> students?.prefixSearch(prefix, limit = 25) ?: emptyList()
            "course_id" -> {
                if (jsonText.contains("\"assignments\"") && courses != null) {
                    courses.prefixSearch(prefix, limit = 25)
                } else {
                    val studentId = findEnclosingStudentId(lines, line - 1)
                    if (studentId != null && enrollments != null) {
                        enrollments
                            .prefixSearch("$studentId${FragmentBuilder.ENROLLMENT_SEPARATOR}$prefix", limit = 25)
                            .map { it.substringAfter(FragmentBuilder.ENROLLMENT_SEPARATOR) }
                    } else {
                        courses?.prefixSearch(prefix, limit = 25) ?: emptyList()
                    }
                }
            }
            else -> emptyList()
        }
    }

    private fun findEnclosingStudentId(lines: List<String>, lineIndex: Int): String? {
        for (i in lineIndex downTo maxOf(0, lineIndex - 10)) {
            val line = lines[i]
            studentInBlockRegex.find(line)?.let { return it.groupValues[1] }
            if (line.contains("{")) break
        }
        for (i in (lineIndex + 1)..minOf(lines.lastIndex, lineIndex + 10)) {
            val line = lines[i]
            studentInBlockRegex.find(line)?.let { return it.groupValues[1] }
            if (line.contains("}")) break
        }
        return null
    }

    companion object {
        val VALID_GRADES = listOf("A", "A-", "B+", "B", "B-", "C+", "C", "C-", "D", "F")
    }
}
