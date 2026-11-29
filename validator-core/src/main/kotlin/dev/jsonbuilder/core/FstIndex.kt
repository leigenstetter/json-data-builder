package dev.jsonbuilder.core

import org.apache.lucene.store.ByteArrayDataInput
import org.apache.lucene.store.OutputStreamDataOutput
import org.apache.lucene.util.BytesRef
import org.apache.lucene.util.IntsRefBuilder
import org.apache.lucene.util.automaton.ByteRunAutomaton
import org.apache.lucene.util.automaton.LevenshteinAutomata
import org.apache.lucene.util.automaton.Operations
import org.apache.lucene.util.automaton.UTF32ToUTF8
import org.apache.lucene.util.fst.BytesRefFSTEnum
import org.apache.lucene.util.fst.FST
import org.apache.lucene.util.fst.FSTCompiler
import org.apache.lucene.util.fst.NoOutputs
import org.apache.lucene.util.fst.Util
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * Memory-efficient Finite State Transducer (FST) wrapper backed by Apache Lucene.
 * Supports exact membership, prefix search (autocomplete), and automaton-guided
 * Levenshtein fuzzy search ("Did you mean?").
 */
class FstIndex private constructor(private val fst: FST<Any>) : FragmentLookup {

    override fun contains(key: String): Boolean {
        return Util.get(fst, BytesRef(key)) != null
    }

    override fun prefixSearch(prefix: String, limit: Int): List<String> {
        if (limit <= 0) return emptyList()
        val results = ArrayList<String>(minOf(limit, 16))
        val fstEnum = BytesRefFSTEnum(fst)
        val prefixBytes = BytesRef(prefix)
        var current = fstEnum.seekCeil(prefixBytes)
        while (current != null && results.size < limit) {
            val value = current.input.utf8ToString()
            if (!value.startsWith(prefix)) break
            results.add(value)
            current = fstEnum.next()
        }
        return results
    }

    override fun fuzzySearch(term: String, maxEdits: Int, limit: Int): List<String> {
        if (term.isEmpty() || maxEdits <= 0 || limit <= 0) return emptyList()
        val boundedEdits = minOf(maxEdits, LevenshteinAutomata.MAXIMUM_SUPPORTED_DISTANCE)
        val utf32 = LevenshteinAutomata(term, true).toAutomaton(boundedEdits)
        val utf8 = Operations.determinize(UTF32ToUTF8().convert(utf32), Operations.DEFAULT_DETERMINIZE_WORK_LIMIT)
        val runAutomaton = ByteRunAutomaton(utf8)

        val results = ArrayList<String>(limit)
        val reader = fst.getBytesReader()
        val rootArc = fst.getFirstArc(FST.Arc<Any>())
        val buffer = ByteArray(256)

        fun dfs(arc: FST.Arc<Any>, autoState: Int, depth: Int) {
            if (results.size >= limit) return
            if (arc.isFinal && runAutomaton.isAccept(autoState)) {
                results.add(String(buffer, 0, depth, Charsets.UTF_8))
                if (results.size >= limit) return
            }
            if (!FST.targetHasArcs(arc)) return

            val childArc = FST.Arc<Any>()
            fst.readFirstTargetArc(arc, childArc, reader)
            while (true) {
                val label = childArc.label()
                if (label != FST.END_LABEL) {
                    val nextState = runAutomaton.step(autoState, label)
                    if (nextState != -1 && depth < buffer.size) {
                        buffer[depth] = label.toByte()
                        dfs(childArc, nextState, depth + 1)
                        if (results.size >= limit) return
                    }
                }
                if (childArc.isLast) break
                fst.readNextArc(childArc, reader)
            }
        }

        dfs(rootArc, 0, 0)
        return results
    }

    companion object {
        fun buildAndSave(keys: Iterable<String>, outputPath: Path) {
            Files.createDirectories(outputPath.parent)
            val sorted = keys.distinct().map { BytesRef(it) }.sorted()
            val outputs = NoOutputs.getSingleton()
            val compiler = FSTCompiler.Builder(FST.INPUT_TYPE.BYTE1, outputs).build()
            val intsRef = IntsRefBuilder()
            for (bytes in sorted) {
                Util.toIntsRef(bytes, intsRef)
                compiler.add(intsRef.get(), outputs.noOutput)
            }
            val fst = FST.fromFSTReader(compiler.compile(), compiler.getFSTReader())
            OutputStreamDataOutput(BufferedOutputStream(Files.newOutputStream(outputPath))).use { out ->
                fst.save(out, out)
            }
        }

        fun load(path: Path): FstIndex {
            val bytes = Files.readAllBytes(path)
            val input = ByteArrayDataInput(bytes)
            val outputs = NoOutputs.getSingleton()
            val metadata = FST.readMetadata(input, outputs)
            val fst = FST(metadata, input)
            return FstIndex(fst)
        }
    }
}
