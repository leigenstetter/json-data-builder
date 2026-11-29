package dev.jsonbuilder.core

import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Path

/**
 * IDE-independent validation engine combining:
 * 1) JSON syntax + source-span tracking
 * 2) Constant JSON Schema validation (structure, types, grade enum)
 * 3) Lucene FST domain validation for students and student->course enrollments
 *    with per-fragment policies (error / warn / prune) and Levenshtein suggestions.
 *
 * Supports both single-fragment mode and lazy-loaded per-university fragments
 * (when `"university": "<id>"` is present in the input).
 */
class JsonValidator(
    private val schemaValidator: ConstantSchemaValidator,
    private val policyConfig: PolicyConfig,
    private val fragmentStore: FstFragmentStore
) {
    private val mapper = jacksonObjectMapper()

    fun validate(jsonText: String): ValidationResult {
        val parsed = when (val outcome = JsonSpanParser.parse(jsonText)) {
            is ParseOutcome.SyntaxError -> return ValidationResult(listOf(outcome.diagnostic))
            is ParseOutcome.Success -> outcome.document
        }

        val diagnostics = ArrayList<Diagnostic>()
        diagnostics.addAll(schemaValidator.validate(jsonText, parsed))

        val (activeStudentsFst, activeEnrollmentsFst) = resolveFsts(parsed, diagnostics)
            ?: return ValidationResult(diagnostics)

        val studentsPolicy = policyConfig.fragments["students"] ?: FragmentPolicy("students.fst")
        val enrollmentsPolicy = policyConfig.fragments["enrollments"] ?: FragmentPolicy("enrollments.fst")
        val prunedIndices = HashSet<Int>()

        for (entry in parsed.grades) {
            val student = entry.studentId
            val course = entry.courseId

            var studentValid = false
            if (student != null) {
                if (activeStudentsFst.contains(student.value)) {
                    studentValid = true
                } else {
                    val suggestions = activeStudentsFst.fuzzySearch(
                        term = student.value,
                        maxEdits = studentsPolicy.suggestMaxDistance,
                        limit = 5
                    )
                    diagnostics.add(
                        Diagnostic(
                            path = "$.grades[${entry.index}].student_id",
                            span = student.span,
                            severity = policyToSeverity(studentsPolicy.onMissing),
                            code = "UNKNOWN_STUDENT",
                            message = "Student '${student.value}' not found in fragment 'students' (policy: ${studentsPolicy.onMissing.name.lowercase()})",
                            suggestions = suggestions
                        )
                    )
                    if (studentsPolicy.onMissing == MissingPolicy.PRUNE) {
                        prunedIndices.add(entry.index)
                    }
                }
            }

            if (student != null && course != null && studentValid) {
                val enrollmentKey = "${student.value}${FragmentBuilder.ENROLLMENT_SEPARATOR}${course.value}"
                if (!activeEnrollmentsFst.contains(enrollmentKey)) {
                    val takenCourses = activeEnrollmentsFst
                        .prefixSearch("${student.value}${FragmentBuilder.ENROLLMENT_SEPARATOR}", limit = 50)
                        .map { it.substringAfter(FragmentBuilder.ENROLLMENT_SEPARATOR) }

                    val suggestions = rankByDistance(
                        target = course.value,
                        candidates = takenCourses,
                        maxDistance = enrollmentsPolicy.suggestMaxDistance
                    ).ifEmpty { takenCourses.take(5) }

                    diagnostics.add(
                        Diagnostic(
                            path = "$.grades[${entry.index}].course_id",
                            span = course.span,
                            severity = policyToSeverity(enrollmentsPolicy.onMissing),
                            code = "COURSE_NOT_TAKEN",
                            message = "Student '${student.value}' has not taken course '${course.value}' (policy: ${enrollmentsPolicy.onMissing.name.lowercase()})",
                            suggestions = suggestions
                        )
                    )
                    if (enrollmentsPolicy.onMissing == MissingPolicy.PRUNE) {
                        prunedIndices.add(entry.index)
                    }
                }
            }
        }

        val prunedJson = if (prunedIndices.isNotEmpty()) {
            buildPrunedJson(jsonText, prunedIndices)
        } else {
            null
        }

        return ValidationResult(
            diagnostics = diagnostics,
            prunedCount = prunedIndices.size,
            prunedJson = prunedJson
        )
    }

    private fun resolveFsts(
        parsed: SpannedDocument,
        diagnostics: MutableList<Diagnostic>
    ): Pair<FstIndex, FstIndex>? {
        val uni = parsed.university
        val resolved = fragmentStore.resolve(uni?.value)
        if (resolved != null) return resolved

        if (uni != null) {
            diagnostics.add(
                Diagnostic(
                    path = "$.university",
                    span = uni.span,
                    severity = Severity.ERROR,
                    code = "UNKNOWN_UNIVERSITY",
                    message = "University fragment '${uni.value}' not found",
                    suggestions = fragmentStore.listUniversities(prefix = "", limit = 5)
                )
            )
        } else {
            diagnostics.add(
                Diagnostic(
                    path = "$",
                    span = SourceSpan(1, 1),
                    severity = Severity.ERROR,
                    code = "MISSING_UNIVERSITY",
                    message = "No 'university' specified and no default FSTs found"
                )
            )
        }
        return null
    }

    private fun buildPrunedJson(jsonText: String, prunedIndices: Set<Int>): String {
        val root = mapper.readTree(jsonText) as ObjectNode
        val gradesNode = root.get("grades") as? ArrayNode
        if (gradesNode != null) {
            val kept = mapper.createArrayNode()
            for (i in 0 until gradesNode.size()) {
                if (i !in prunedIndices) {
                    kept.add(gradesNode.get(i))
                }
            }
            root.set<ArrayNode>("grades", kept)
        }
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root)
    }

    private fun policyToSeverity(policy: MissingPolicy): Severity {
        return when (policy) {
            MissingPolicy.ERROR -> Severity.ERROR
            MissingPolicy.WARN, MissingPolicy.PRUNE -> Severity.WARNING
        }
    }

    private fun rankByDistance(target: String, candidates: List<String>, maxDistance: Int): List<String> {
        return candidates
            .map { it to levenshtein(target, it) }
            .filter { (_, dist) -> dist <= maxDistance }
            .sortedBy { (_, dist) -> dist }
            .map { (value, _) -> value }
            .take(5)
    }

    private fun levenshtein(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val temp = dp[j]
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + cost)
                prev = temp
            }
        }
        return dp[b.length]
    }

    companion object {
        fun fromPaths(
            schemaPath: Path,
            policyPath: Path,
            fstDir: Path
        ): JsonValidator = fromPaths(schemaPath, policyPath, listOf(fstDir))

        fun fromPaths(
            schemaPath: Path,
            policyPath: Path,
            fstSearchDirs: List<Path>
        ): JsonValidator {
            val mapper = jacksonObjectMapper()
            val policyConfig = mapper.readValue(policyPath.toFile(), PolicyConfig::class.java)
            val studentsFstName = policyConfig.fragments["students"]?.fst ?: "students.fst"
            val enrollmentsFstName = policyConfig.fragments["enrollments"]?.fst ?: "enrollments.fst"

            val store = FstFragmentStore(
                searchDirs = fstSearchDirs,
                studentsFileName = studentsFstName,
                enrollmentsFileName = enrollmentsFstName
            )

            return JsonValidator(
                schemaValidator = ConstantSchemaValidator(schemaPath),
                policyConfig = policyConfig,
                fragmentStore = store
            )
        }
    }
}
