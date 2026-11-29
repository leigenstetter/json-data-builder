package dev.jsonbuilder.core

import java.util.NavigableSet
import java.util.TreeSet

/**
 * Common lookup abstraction for both immutable Lucene FSTs and
 * in-memory pipeline overlays.
 */
interface FragmentLookup {
    fun contains(key: String): Boolean
    fun prefixSearch(prefix: String, limit: Int = 25): List<String>
    fun fuzzySearch(term: String, maxEdits: Int = 2, limit: Int = 5): List<String>
}

/**
 * Combines an immutable base FragmentLookup (e.g. a 50 MB .fst file) with
 * a small in-memory NavigableSet overlay produced by earlier pipeline steps,
 * avoiding any FST rebuilds during interactive editing.
 */
class LayeredFragment(
    private val base: FragmentLookup?,
    private val overlay: NavigableSet<String> = TreeSet()
) : FragmentLookup {

    override fun contains(key: String): Boolean {
        return overlay.contains(key) || (base?.contains(key) == true)
    }

    override fun prefixSearch(prefix: String, limit: Int): List<String> {
        if (limit <= 0) return emptyList()
        val results = LinkedHashSet<String>()
        val upperBound = prefix + Character.MAX_VALUE
        for (item in overlay.subSet(prefix, true, upperBound, true)) {
            results.add(item)
            if (results.size >= limit) break
        }
        if (results.size < limit && base != null) {
            for (item in base.prefixSearch(prefix, limit)) {
                results.add(item)
                if (results.size >= limit) break
            }
        }
        return results.toList()
    }

    override fun fuzzySearch(term: String, maxEdits: Int, limit: Int): List<String> {
        if (term.isEmpty() || maxEdits <= 0 || limit <= 0) return emptyList()
        val overlayMatches = overlay
            .map { it to levenshtein(term, it) }
            .filter { (_, d) -> d <= maxEdits }
            .sortedBy { (_, d) -> d }
            .map { (k, _) -> k }

        val results = LinkedHashSet<String>()
        for (m in overlayMatches) {
            results.add(m)
            if (results.size >= limit) return results.toList()
        }
        if (base != null) {
            for (m in base.fuzzySearch(term, maxEdits, limit)) {
                results.add(m)
                if (results.size >= limit) break
            }
        }
        return results.toList()
    }

    companion object {
        internal fun levenshtein(a: String, b: String): Int {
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
    }
}
