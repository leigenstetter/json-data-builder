package dev.jsonbuilder.cli

import dev.jsonbuilder.core.FragmentBuilder
import dev.jsonbuilder.core.PipelineValidator
import dev.jsonbuilder.core.JsonValidator
import dev.jsonbuilder.core.Severity
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    if (args.isEmpty()) {
        printUsage()
        exitProcess(1)
    }

    when (args[0]) {
        "build-fragments" -> {
            val inputsDir = Path.of(argValue(args, "--inputs") ?: "data/inputs")
            val outDir = Path.of(argValue(args, "--out") ?: "data/fst")
            val start = System.nanoTime()
            val summary = FragmentBuilder.buildAll(inputsDir, outDir)
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            println("Built FST fragments in ${elapsedMs} ms:")
            println("  students:    ${summary.studentCount} keys -> ${summary.studentsFst}")
            println("  enrollments: ${summary.enrollmentCount} keys -> ${summary.enrollmentsFst}")
        }

        "validate" -> {
            val inputFile = args.getOrNull(1)?.takeIf { !it.startsWith("--") }
                ?: run {
                    System.err.println("Missing <input.json> argument.")
                    printUsage()
                    exitProcess(1)
                }
            val inputPath = Path.of(inputFile)
            val schemaPath = Path.of(argValue(args, "--schema") ?: "schema/grade-assignment.schema.json")
            val policyPath = Path.of(argValue(args, "--policy") ?: "schema/fragments.policy.json")
            val fstDir = Path.of(argValue(args, "--fst") ?: "data/fst")
            val pruneOut = argValue(args, "--prune-out")?.let { Path.of(it) }

            val validator = JsonValidator.fromPaths(schemaPath, policyPath, fstDir)
            val hasErrors = runValidateOnce(validator, inputPath, pruneOut)
            if (hasErrors) exitProcess(1)
        }

        "watch" -> {
            val inputFile = args.getOrNull(1)?.takeIf { !it.startsWith("--") }
                ?: run {
                    System.err.println("Missing <input.json> argument.")
                    printUsage()
                    exitProcess(1)
                }
            val inputPath = Path.of(inputFile).toAbsolutePath()
            val schemaPath = Path.of(argValue(args, "--schema") ?: "schema/grade-assignment.schema.json")
            val policyPath = Path.of(argValue(args, "--policy") ?: "schema/fragments.policy.json")
            val fstDir = Path.of(argValue(args, "--fst") ?: "data/fst")

            val validator = JsonValidator.fromPaths(schemaPath, policyPath, fstDir)
            println("Watching $inputPath (Ctrl+C to stop)...")
            runValidateOnce(validator, inputPath, null)

            val watchService = FileSystems.getDefault().newWatchService()
            inputPath.parent.register(watchService, StandardWatchEventKinds.ENTRY_MODIFY)
            while (true) {
                val key = watchService.take()
                var changed = false
                for (event in key.pollEvents()) {
                    val changedFile = event.context() as? Path ?: continue
                    if (inputPath.fileName == changedFile) {
                        changed = true
                    }
                }
                if (changed) {
                    println("\n--- Re-validating ${inputPath.fileName} ---")
                    runValidateOnce(validator, inputPath, null)
                }
                if (!key.reset()) break
            }
        }

        "validate-pipeline" -> {
            val pipelineFile = args.getOrNull(1)?.takeIf { !it.startsWith("--") } ?: "pipeline/pipeline.json"
            val policyPath = Path.of(argValue(args, "--policy") ?: "schema/fragments.policy.json")
            val fstDir = Path.of(argValue(args, "--fst") ?: "data/fst")
            val start = System.nanoTime()
            val validator = PipelineValidator.fromPath(Path.of(pipelineFile), policyPath, listOf(fstDir))
            val result = validator.validate()
            val elapsedMs = (System.nanoTime() - start) / 1_000_000.0
            println("Pipeline order: ${result.stepOrder.joinToString(" -> ")}")
            var totalDiags = 0
            for ((file, diags) in result.diagnosticsByFile) {
                if (diags.isEmpty()) {
                    println("  OK: $file")
                } else {
                    for (d in diags) {
                        totalDiags++
                        val level = if (d.severity == Severity.ERROR) "ERROR" else "WARN "
                        println("  $file:${d.span.line}:${d.span.column}: $level [${d.code}] (${d.path}) ${d.message}")
                        if (d.suggestions.isNotEmpty()) {
                            println("    Did you mean: ${d.suggestions.joinToString(", ")}")
                        }
                    }
                }
            }
            println("Finished pipeline validation in %.2f ms ($totalDiags diagnostic(s))".format(elapsedMs))
            if (result.hasErrors) exitProcess(1)
        }

        else -> {
            System.err.println("Unknown command: ${args[0]}")
            printUsage()
            exitProcess(1)
        }
    }
}

private fun runValidateOnce(validator: JsonValidator, inputPath: Path, pruneOut: Path?): Boolean {
    val start = System.nanoTime()
    val text = Files.readString(inputPath)
    val result = validator.validate(text)
    val elapsedMs = (System.nanoTime() - start) / 1_000_000.0

    if (result.diagnostics.isEmpty()) {
        println("OK: $inputPath (0 issues, %.2f ms)".format(elapsedMs))
        return false
    }

    for (d in result.diagnostics) {
        val level = if (d.severity == Severity.ERROR) "ERROR" else "WARN "
        println("$inputPath:${d.span.line}:${d.span.column}: $level [${d.code}] (${d.path}) ${d.message}")
        if (d.suggestions.isNotEmpty()) {
            println("  Did you mean: ${d.suggestions.joinToString(", ")}")
        }
    }

    if (pruneOut != null && result.prunedJson != null) {
        Files.writeString(pruneOut, result.prunedJson)
        println("Wrote pruned output (${result.prunedCount} entry/entries removed) to $pruneOut")
    }

    println("Finished in %.2f ms (${result.diagnostics.size} diagnostic(s))".format(elapsedMs))
    return result.hasErrors
}

private fun argValue(args: Array<String>, flag: String): String? {
    val idx = args.indexOf(flag)
    return if (idx != -1 && idx + 1 < args.size) args[idx + 1] else null
}

private fun printUsage() {
    println(
        """
        Usage:
          build-fragments [--inputs <dir>] [--out <dir>]
          validate <input.json> [--schema <path>] [--policy <path>] [--fst <dir>] [--prune-out <path>]
          validate-pipeline [<pipeline.json>] [--policy <path>] [--fst <dir>]
          watch <input.json> [--schema <path>] [--policy <path>] [--fst <dir>]
        """.trimIndent()
    )
}
