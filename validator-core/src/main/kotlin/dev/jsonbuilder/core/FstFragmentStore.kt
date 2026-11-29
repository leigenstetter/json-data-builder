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
    private val studentsFileName: String = "students.fst",
    private val enrollmentsFileName: String = "enrollments.fst",
    private val maxCached: Int = 8
) {
    private data class CachedEntry(
        val studentsMtime: FileTime,
        val enrollmentsMtime: FileTime,
        val studentsFst: FstIndex,
        val enrollmentsFst: FstIndex
    )

    private val lock = Any()
    private val cache = object : LinkedHashMap<String, CachedEntry>(maxCached + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedEntry>): Boolean {
            return size > maxCached
        }
    }

    fun resolve(universityId: String?): Pair<FstIndex, FstIndex>? {
        val cacheKey = universityId ?: DEFAULT_KEY
        val paths = findPairPaths(universityId) ?: return null
        val (sPath, ePath) = paths
        val sMtime = Files.getLastModifiedTime(sPath)
        val eMtime = Files.getLastModifiedTime(ePath)

        synchronized(lock) {
            val existing = cache[cacheKey]
            if (existing != null && existing.studentsMtime == sMtime && existing.enrollmentsMtime == eMtime) {
                return existing.studentsFst to existing.enrollmentsFst
            }
        }

        val loadedStudents = FstIndex.load(sPath)
        val loadedEnrollments = FstIndex.load(ePath)

        synchronized(lock) {
            cache[cacheKey] = CachedEntry(sMtime, eMtime, loadedStudents, loadedEnrollments)
        }
        return loadedStudents to loadedEnrollments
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

    private fun findPairPaths(universityId: String?): Pair<Path, Path>? {
        for (dir in searchDirs) {
            val targetDir = if (universityId != null) dir.resolve(universityId) else dir
            val sPath = targetDir.resolve(studentsFileName)
            val ePath = targetDir.resolve(enrollmentsFileName)
            if (Files.exists(sPath) && Files.exists(ePath)) {
                return sPath to ePath
            }
        }
        return null
    }

    companion object {
        private const val DEFAULT_KEY = "__default__"
    }
}
