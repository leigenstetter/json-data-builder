package dev.jsonbuilder.core

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonParseException
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap

enum class PipelineStepKind {
    REGISTER_STUDENTS,
    CREATE_COURSES,
    ASSIGN_COURSES,
    ASSIGN_GRADES
}

data class PipelineStepConfig(
    val kind: PipelineStepKind,
    val file: String,
    val schema: String,
    @JsonProperty("depends_on")
    val dependsOn: List<String> = emptyList()
)

data class PipelineConfig(
    val steps: Map<String, PipelineStepConfig> = emptyMap()
)

data class StepLookups(
    val students: FragmentLookup?,
    val courses: FragmentLookup?,
    val enrollments: FragmentLookup?
)

data class PipelineValidationResult(
    val stepOrder: List<String>,
    val diagnosticsByFile: Map<Path, List<Diagnostic>>,
    val lookupsByFile: Map<Path, StepLookups> = emptyMap(),
    val effectiveStudents: FragmentLookup? = null,
    val effectiveCourses: FragmentLookup? = null,
    val effectiveEnrollments: FragmentLookup? = null
) {
    val hasErrors: Boolean
        get() = diagnosticsByFile.values.flatten().any { it.severity == Severity.ERROR }
}

/**
 * Validates a multi-step pipeline in topological DAG order, propagating
 * newly registered students, courses, and enrollments as lightweight in-memory
 * overlays on top of immutable base FSTs.
 */
class PipelineValidator(
    private val pipelineDir: Path,
    private val config: PipelineConfig,
    private val policyConfig: PolicyConfig,
    private val fragmentStore: FstFragmentStore
) {
    private val mapper = jacksonObjectMapper()
    private val jsonFactory = JsonFactory()
    private val schemaCache = ConcurrentHashMap<Path, ConstantSchemaValidator>()

    fun stepFilePaths(): Set<Path> {
        return config.steps.values.map { pipelineDir.resolve(it.file).toAbsolutePath().normalize() }.toSet()
    }

    fun validate(overrides: Map<Path, String> = emptyMap()): PipelineValidationResult {
        val normalizedOverrides = overrides.mapKeys { (k, _) -> k.toAbsolutePath().normalize() }
        val order = topologicalSort(config.steps)

        val studentsOverlay = TreeSet<String>()
        val coursesOverlay = TreeSet<String>()
        val enrollmentsOverlay = TreeSet<String>()
        val diagnosticsByFile = LinkedHashMap<Path, List<Diagnostic>>()
        val lookupsByFile = LinkedHashMap<Path, StepLookups>()

        var lastStudentsLookup: FragmentLookup? = null
        var lastCoursesLookup: FragmentLookup? = null
        var lastEnrollmentsLookup: FragmentLookup? = null

        for (stepName in order) {
            val step = config.steps.getValue(stepName)
            val filePath = pipelineDir.resolve(step.file).toAbsolutePath().normalize()
            val schemaPath = pipelineDir.resolve(step.schema).toAbsolutePath().normalize()
            val text = normalizedOverrides[filePath] ?: Files.readString(filePath)

            val (universityId, stepDiags, extracted) = parseAndValidateStep(
                step = step,
                schemaPath = schemaPath,
                text = text,
                studentsOverlay = studentsOverlay,
                coursesOverlay = coursesOverlay,
                enrollmentsOverlay = enrollmentsOverlay
            )

            diagnosticsByFile[filePath] = stepDiags

            val basePair = fragmentStore.resolve(universityId)
            val baseCourses = fragmentStore.resolveSingle(universityId, "courses.fst")
            val stepStudents = LayeredFragment(basePair?.first, TreeSet(studentsOverlay))
            val stepCourses = LayeredFragment(baseCourses, TreeSet(coursesOverlay))
            val stepEnrollments = LayeredFragment(basePair?.second, TreeSet(enrollmentsOverlay))
            lookupsByFile[filePath] = StepLookups(stepStudents, stepCourses, stepEnrollments)

            when (step.kind) {
                PipelineStepKind.REGISTER_STUDENTS -> studentsOverlay.addAll(extracted.students)
                PipelineStepKind.CREATE_COURSES -> coursesOverlay.addAll(extracted.courses)
                PipelineStepKind.ASSIGN_COURSES -> enrollmentsOverlay.addAll(extracted.enrollments)
                PipelineStepKind.ASSIGN_GRADES -> Unit
            }

            lastStudentsLookup = LayeredFragment(basePair?.first, TreeSet(studentsOverlay))
            lastCoursesLookup = LayeredFragment(baseCourses, TreeSet(coursesOverlay))
            lastEnrollmentsLookup = LayeredFragment(basePair?.second, TreeSet(enrollmentsOverlay))
        }

        return PipelineValidationResult(
            stepOrder = order,
            diagnosticsByFile = diagnosticsByFile,
            lookupsByFile = lookupsByFile,
            effectiveStudents = lastStudentsLookup,
            effectiveCourses = lastCoursesLookup,
            effectiveEnrollments = lastEnrollmentsLookup
        )
    }

    private data class ExtractedStepData(
        val students: List<String> = emptyList(),
        val courses: List<String> = emptyList(),
        val enrollments: List<String> = emptyList()
    )

    private data class StepEvalOutcome(
        val universityId: String?,
        val diagnostics: List<Diagnostic>,
        val extracted: ExtractedStepData
    )

    private fun parseAndValidateStep(
        step: PipelineStepConfig,
        schemaPath: Path,
        text: String,
        studentsOverlay: TreeSet<String>,
        coursesOverlay: TreeSet<String>,
        enrollmentsOverlay: TreeSet<String>
    ): StepEvalOutcome {
        val diagnostics = ArrayList<Diagnostic>()
        val fieldSpans = LinkedHashMap<String, SourceSpan>()
        val parsed = try {
            parseStepItems(text, fieldSpans)
        } catch (e: JsonParseException) {
            val loc = e.location
            diagnostics.add(
                Diagnostic(
                    path = "$",
                    span = SourceSpan((loc?.lineNr ?: 1).coerceAtLeast(1), (loc?.columnNr ?: 1).coerceAtLeast(1)),
                    severity = Severity.ERROR,
                    code = "SYNTAX_ERROR",
                    message = e.originalMessage ?: "Invalid JSON syntax"
                )
            )
            return StepEvalOutcome(null, diagnostics, ExtractedStepData())
        }

        // 1. Constant JSON Schema validation
        val schemaValidator = schemaCache.computeIfAbsent(schemaPath) { ConstantSchemaValidator(it) }
        for (msg in schemaValidator.validate(text, SpannedDocument(fieldSpans = fieldSpans))) {
            diagnostics.add(msg)
        }

        // 2. Resolve base FSTs + wrap with current overlays
        val basePair = fragmentStore.resolve(parsed.university?.value)
        if (parsed.university != null && basePair == null) {
            diagnostics.add(
                Diagnostic(
                    path = "$.university",
                    span = parsed.university.span,
                    severity = Severity.ERROR,
                    code = "UNKNOWN_UNIVERSITY",
                    message = "University fragment '${parsed.university.value}' not found",
                    suggestions = fragmentStore.listUniversities("", 5)
                )
            )
            return StepEvalOutcome(parsed.university.value, diagnostics, ExtractedStepData())
        }
        val baseCourses = fragmentStore.resolveSingle(parsed.university?.value, "courses.fst")

        val effectiveStudents = LayeredFragment(basePair?.first, studentsOverlay)
        val effectiveCourses = LayeredFragment(baseCourses, coursesOverlay)
        val effectiveEnrollments = LayeredFragment(basePair?.second, enrollmentsOverlay)

        val studentsPolicy = policyConfig.fragments["students"] ?: FragmentPolicy("students.fst")
        val enrollmentsPolicy = policyConfig.fragments["enrollments"] ?: FragmentPolicy("enrollments.fst")

        return when (step.kind) {
            PipelineStepKind.REGISTER_STUDENTS -> {
                val newStudents = ArrayList<String>()
                for ((idx, item) in parsed.items.withIndex()) {
                    val s = item["student_id"] ?: continue
                    if (effectiveStudents.contains(s.value) || s.value in newStudents) {
                        diagnostics.add(
                            Diagnostic(
                                path = "$.students[$idx].student_id",
                                span = s.span,
                                severity = Severity.WARNING,
                                code = "DUPLICATE_STUDENT",
                                message = "Student '${s.value}' is already registered"
                            )
                        )
                    } else {
                        newStudents.add(s.value)
                    }
                }
                StepEvalOutcome(parsed.university?.value, diagnostics, ExtractedStepData(students = newStudents))
            }

            PipelineStepKind.CREATE_COURSES -> {
                val newCourses = ArrayList<String>()
                for ((idx, item) in parsed.items.withIndex()) {
                    val c = item["course_id"] ?: continue
                    if (effectiveCourses.contains(c.value) || c.value in newCourses) {
                        diagnostics.add(
                            Diagnostic(
                                path = "$.courses[$idx].course_id",
                                span = c.span,
                                severity = Severity.WARNING,
                                code = "DUPLICATE_COURSE",
                                message = "Course '${c.value}' already exists"
                            )
                        )
                    } else {
                        newCourses.add(c.value)
                    }
                }
                StepEvalOutcome(parsed.university?.value, diagnostics, ExtractedStepData(courses = newCourses))
            }

            PipelineStepKind.ASSIGN_COURSES -> {
                val newEnrollments = ArrayList<String>()
                for ((idx, item) in parsed.items.withIndex()) {
                    val s = item["student_id"]
                    val c = item["course_id"]
                    var sOk = false
                    var cOk = false
                    if (s != null) {
                        if (effectiveStudents.contains(s.value)) {
                            sOk = true
                        } else {
                            diagnostics.add(
                                Diagnostic(
                                    path = "$.assignments[$idx].student_id",
                                    span = s.span,
                                    severity = Severity.ERROR,
                                    code = "UNKNOWN_STUDENT",
                                    message = "Student '${s.value}' not found in base FST or earlier pipeline steps",
                                    suggestions = effectiveStudents.fuzzySearch(s.value, studentsPolicy.suggestMaxDistance, 5)
                                )
                            )
                        }
                    }
                    if (c != null) {
                        if (effectiveCourses.contains(c.value)) {
                            cOk = true
                        } else {
                            diagnostics.add(
                                Diagnostic(
                                    path = "$.assignments[$idx].course_id",
                                    span = c.span,
                                    severity = Severity.ERROR,
                                    code = "UNKNOWN_COURSE",
                                    message = "Course '${c.value}' not found in base FST or earlier pipeline steps",
                                    suggestions = effectiveCourses.fuzzySearch(c.value, 2, 5)
                                )
                            )
                        }
                    }
                    if (sOk && cOk && s != null && c != null) {
                        newEnrollments.add("${s.value}${FragmentBuilder.ENROLLMENT_SEPARATOR}${c.value}")
                    }
                }
                StepEvalOutcome(parsed.university?.value, diagnostics, ExtractedStepData(enrollments = newEnrollments))
            }

            PipelineStepKind.ASSIGN_GRADES -> {
                for ((idx, item) in parsed.items.withIndex()) {
                    val s = item["student_id"]
                    val c = item["course_id"]
                    var sOk = false
                    if (s != null) {
                        if (effectiveStudents.contains(s.value)) {
                            sOk = true
                        } else {
                            diagnostics.add(
                                Diagnostic(
                                    path = "$.grades[$idx].student_id",
                                    span = s.span,
                                    severity = Severity.ERROR,
                                    code = "UNKNOWN_STUDENT",
                                    message = "Student '${s.value}' not found in base FST or earlier pipeline steps",
                                    suggestions = effectiveStudents.fuzzySearch(s.value, studentsPolicy.suggestMaxDistance, 5)
                                )
                            )
                        }
                    }
                    if (sOk && s != null && c != null) {
                        val key = "${s.value}${FragmentBuilder.ENROLLMENT_SEPARATOR}${c.value}"
                        if (!effectiveEnrollments.contains(key)) {
                            val taken = effectiveEnrollments
                                .prefixSearch("${s.value}${FragmentBuilder.ENROLLMENT_SEPARATOR}", 50)
                                .map { it.substringAfter(FragmentBuilder.ENROLLMENT_SEPARATOR) }
                            val suggestions = taken
                                .map { it to LayeredFragment.levenshtein(c.value, it) }
                                .filter { (_, d) -> d <= enrollmentsPolicy.suggestMaxDistance }
                                .sortedBy { (_, d) -> d }
                                .map { (v, _) -> v }
                                .ifEmpty { taken.take(5) }
                            diagnostics.add(
                                Diagnostic(
                                    path = "$.grades[$idx].course_id",
                                    span = c.span,
                                    severity = Severity.ERROR,
                                    code = "COURSE_NOT_TAKEN",
                                    message = "Student '${s.value}' has not taken course '${c.value}'",
                                    suggestions = suggestions
                                )
                            )
                        }
                    }
                }
                StepEvalOutcome(parsed.university?.value, diagnostics, ExtractedStepData())
            }
        }
    }

    private data class ParsedStep(
        val university: SpannedValue?,
        val items: List<Map<String, SpannedValue>>
    )

    private fun parseStepItems(text: String, fieldSpans: MutableMap<String, SourceSpan>): ParsedStep {
        var university: SpannedValue? = null
        val items = ArrayList<Map<String, SpannedValue>>()

        jsonFactory.createParser(text).use { p ->
            if (p.nextToken() != JsonToken.START_OBJECT) return ParsedStep(null, emptyList())
            while (p.nextToken() != JsonToken.END_OBJECT) {
                val rootField = p.currentName() ?: continue
                val tok = p.nextToken() ?: break
                if (rootField == "university" && tok == JsonToken.VALUE_STRING) {
                    val span = tokenSpan(p)
                    fieldSpans["$.university"] = span
                    university = SpannedValue(p.text, span)
                } else if (tok == JsonToken.START_ARRAY && rootField in setOf("students", "courses", "assignments", "grades")) {
                    var idx = 0
                    while (p.nextToken() != JsonToken.END_ARRAY) {
                        if (p.currentToken() == JsonToken.START_OBJECT) {
                            val map = LinkedHashMap<String, SpannedValue>()
                            while (p.nextToken() != JsonToken.END_OBJECT) {
                                val f = p.currentName() ?: continue
                                val vt = p.nextToken() ?: break
                                val span = tokenSpan(p)
                                fieldSpans["$.$rootField[$idx].$f"] = span
                                if (vt == JsonToken.VALUE_STRING) {
                                    map[f] = SpannedValue(p.text, span)
                                } else {
                                    p.skipChildren()
                                }
                            }
                            items.add(map)
                            idx++
                        } else {
                            p.skipChildren()
                        }
                    }
                } else {
                    p.skipChildren()
                }
            }
        }
        return ParsedStep(university, items)
    }

    private fun tokenSpan(parser: JsonParser): SourceSpan {
        val start = parser.currentTokenLocation()
        val end = parser.currentLocation()
        val sl = start.lineNr.coerceAtLeast(1)
        val sc = start.columnNr.coerceAtLeast(1)
        return SourceSpan(sl, sc, end.lineNr.coerceAtLeast(sl), end.columnNr.coerceAtLeast(sc + 1))
    }

    private fun topologicalSort(steps: Map<String, PipelineStepConfig>): List<String> {
        val inDegree = HashMap<String, Int>()
        val dependents = HashMap<String, MutableList<String>>()
        for ((name, cfg) in steps) {
            inDegree.putIfAbsent(name, 0)
            for (dep in cfg.dependsOn) {
                require(dep in steps) { "Step '$name' depends on unknown step '$dep'" }
                inDegree[name] = (inDegree[name] ?: 0) + 1
                dependents.computeIfAbsent(dep) { ArrayList() }.add(name)
            }
        }
        val queue = ArrayDeque(inDegree.filterValues { it == 0 }.keys.sorted())
        val order = ArrayList<String>(steps.size)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            order.add(current)
            for (next in dependents[current].orEmpty().sorted()) {
                val deg = (inDegree[next] ?: 1) - 1
                inDegree[next] = deg
                if (deg == 0) queue.addLast(next)
            }
        }
        check(order.size == steps.size) { "Cycle detected in pipeline.json dependencies" }
        return order
    }

    companion object {
        fun fromPath(
            pipelineJsonPath: Path,
            policyPath: Path,
            fstSearchDirs: List<Path>
        ): PipelineValidator {
            val mapper = jacksonObjectMapper()
            val config = mapper.readValue(pipelineJsonPath.toFile(), PipelineConfig::class.java)
            val policyConfig = if (Files.exists(policyPath)) {
                mapper.readValue(policyPath.toFile(), PolicyConfig::class.java)
            } else {
                PolicyConfig()
            }
            val store = FstFragmentStore(
                searchDirs = fstSearchDirs,
                studentsFileName = policyConfig.fragments["students"]?.fst ?: "students.fst",
                enrollmentsFileName = policyConfig.fragments["enrollments"]?.fst ?: "enrollments.fst"
            )
            return PipelineValidator(
                pipelineDir = pipelineJsonPath.toAbsolutePath().parent,
                config = config,
                policyConfig = policyConfig,
                fragmentStore = store
            )
        }
    }
}
