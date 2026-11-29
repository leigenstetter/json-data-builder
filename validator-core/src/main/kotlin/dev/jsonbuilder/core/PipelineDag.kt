package dev.jsonbuilder.core

import java.nio.file.Path

/**
 * Generic DAG utilities for multi-step pipelines.
 * Domain-specific pipeline validators can reuse this dependency model
 * without duplicating topological sorting or path resolution.
 */
object PipelineDag {
    /**
     * Resolves a deterministic topological execution order for [dependencies]
     * (mapping step name -> list of prerequisite step names).
     */
    fun topologicalSort(dependencies: Map<String, List<String>>): List<String> {
        val inDegree = HashMap<String, Int>()
        val dependents = HashMap<String, MutableList<String>>()
        for ((name, deps) in dependencies) {
            inDegree.putIfAbsent(name, 0)
            for (dep in deps) {
                require(dep in dependencies) { "Step '$name' depends on unknown step '$dep'" }
                inDegree[name] = (inDegree[name] ?: 0) + 1
                dependents.computeIfAbsent(dep) { ArrayList() }.add(name)
            }
        }
        val queue = ArrayDeque(inDegree.filterValues { it == 0 }.keys.sorted())
        val order = ArrayList<String>(dependencies.size)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            order.add(current)
            for (next in dependents[current].orEmpty().sorted()) {
                val deg = (inDegree[next] ?: 1) - 1
                inDegree[next] = deg
                if (deg == 0) queue.addLast(next)
            }
        }
        check(order.size == dependencies.size) { "Cycle detected in pipeline.json dependencies" }
        return order
    }

    /**
     * Resolves and normalizes all step file paths relative to [pipelineDir].
     */
    fun stepFilePaths(pipelineDir: Path, files: Collection<String>): Set<Path> {
        return files.map { pipelineDir.resolve(it).toAbsolutePath().normalize() }.toSet()
    }
}
