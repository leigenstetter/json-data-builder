package dev.jsonbuilder.core

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/**
 * Thread-safe, bounded LRU cache for FST pairs (students + enrollments) across
 * one or more search directories, with automatic hot-reload when .fst files
 * are updated on disk.
 */
class FstFragmentStore(
    private val searchDirs: List<Path>,
    private val fragmentFiles: Map<String, String> = mapOf(
        "students" to "students.fst",
        "enrollments" to "enrollments.fst",
        "courses" to "courses.fst"
    ),
    private val maxCached: Int = 8
) {
    constructor(
        searchDirs: List<Path>,
        studentsFileName: String = "students.fst",
        enrollmentsFileName: String = "enrollments.fst",
        maxCached: Int = 8
    ) : this(
        searchDirs = searchDirs,
        fragmentFiles = mapOf(
            "students" to studentsFileName,
            "enrollments" to enrollmentsFileName,
            "courses" to "courses.fst"
        ),
        maxCached = maxCached
    )

    private val studentsFileName: String get() = fragmentFiles["students"] ?: "students.fst"
    private val enrollmentsFileName: String get() = fragmentFiles["enrollments"] ?: "enrollments.fst"

    private data class CachedEntry(
        val mtimes: Map<String, FileTime>,
        val indexes: Map<String, FstIndex>
    )

    private val lock = Any()
    private val cache = object : LinkedHashMap<String, CachedEntry>(maxCached + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedEntry>): Boolean {
            return size > maxCached
        }
    }

    /**
     * Resolves all configured fragments for [universityId] (or default directory if null),
     * caching by file modification time.
     */
    fun resolveAll(universityId: String?): Map<String, FstIndex> {
        val cacheKey = universityId ?: DEFAULT_KEY
        val resolvedPaths = mutableMapOf<String, Path>()
        val currentMtimes = mutableMapOf<String, FileTime>()

        for ((name, fileName) in fragmentFiles) {
            val path = findFilePath(universityId, fileName) ?: continue
            resolvedPaths[name] = path
            currentMtimes[name] = Files.getLastModifiedTime(path)
        }

        if (resolvedPaths.isEmpty()) return emptyMap()

        synchronized(lock) {
            val existing = cache[cacheKey]
            if (existing != null && existing.mtimes == currentMtimes) {
                return existing.indexes
            }
        }

        val loaded = resolvedPaths.mapValues { (_, path) -> FstIndex.load(path) }

        synchronized(lock) {
            cache[cacheKey] = CachedEntry(currentMtimes, loaded)
        }
        return loaded
    }

    fun resolve(universityId: String?): Pair<FstIndex, FstIndex>? {
        val all = resolveAll(universityId)
        val students = all["students"] ?: return null
        val enrollments = all["enrollments"] ?: return null
        return students to enrollments
    }

    fun resolveSingle(universityId: String?, fileName: String): FstIndex? {
        for (dir in searchDirs) {
            val targetDir = if (universityId != null) dir.resolve(universityId) else dir
            val path = targetDir.resolve(fileName)
            if (Files.exists(path)) {
                return FstIndex.load(path)
            }
        }
        return null
    }

    fun listUniversities(prefix: String = "", limit: Int = 25): List<String> {
        val results = LinkedHashSet<String>()
        for (dir in searchDirs) {
            if (!Files.isDirectory(dir)) continue
            Files.list(dir).use { stream ->
                stream
                    .filter { Files.isDirectory(it) }
                    .map { it.fileName.toString() }
                    .filter { it.startsWith(prefix) }
                    .filter { Files.exists(dir.resolve(it).resolve(studentsFileName)) }
                    .sorted()
                    .limit((limit - results.size).coerceAtLeast(0).toLong())
                    .forEach { results.add(it) }
            }
            if (results.size >= limit) break
        }
        return results.toList()
    }

    private fun findFilePath(universityId: String?, fileName: String): Path? {
        for (dir in searchDirs) {
            val targetDir = if (universityId != null) dir.resolve(universityId) else dir
            val path = targetDir.resolve(fileName)
            if (Files.exists(path)) {
                return path
            }
        }
        return null
    }

    companion object {
        private const val DEFAULT_KEY = "__default__"
    }
}
