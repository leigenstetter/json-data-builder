package dev.jsonbuilder.core

import com.fasterxml.jackson.annotation.JsonProperty

data class SourceSpan(
    val line: Int,
    val column: Int,
    val endLine: Int = line,
    val endColumn: Int = column
)

enum class Severity {
    ERROR,
    WARNING
}

enum class MissingPolicy {
    @JsonProperty("error")
    ERROR,

    @JsonProperty("warn")
    WARN,

    @JsonProperty("prune")
    PRUNE
}

data class FragmentPolicy(
    val fst: String,
    @JsonProperty("on_missing")
    val onMissing: MissingPolicy = MissingPolicy.ERROR,
    @JsonProperty("suggest_max_distance")
    val suggestMaxDistance: Int = 2
)

data class PolicyConfig(
    val fragments: Map<String, FragmentPolicy> = emptyMap()
)

data class Diagnostic(
    val path: String,
    val span: SourceSpan,
    val severity: Severity,
    val code: String,
    val message: String,
    val suggestions: List<String> = emptyList()
)

data class ValidationResult(
    val diagnostics: List<Diagnostic>,
    val prunedCount: Int = 0,
    val prunedJson: String? = null
) {
    val hasErrors: Boolean
        get() = diagnostics.any { it.severity == Severity.ERROR }
}
