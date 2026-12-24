package dev.lyn.kotlin.compiler

import dev.lyn.json.LynJson
import java.nio.file.Path
import java.util.Base64

/**
 * Where the browser's code came from. While the code is written, each statement gets a mark: \u0001, its position in the
 * generated Kotlin, \u0002. plain() takes the marks out; debug() makes a source map of them, so that the browser's tools
 * show the .lynk file and stop at its lines. Only a visitor at the developer's own computer gets it.
 */
class SourceMap(private val files: List<Pair<Unit1, Generated>>) {
    companion object {
        private val BARE = Regex("\u0001([0-9]+)\u0002")
        private val MARK = Regex("\u0001([0-9]+)(?::([0-9]+))?\u0002")
        fun plain(code: String): String = MARK.replace(code, "").replace(Regex(" {2,}"), " ")
        private const val DIGITS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

        private fun StringBuilder.number(v: Int) {
            var n = if (v < 0) (-v shl 1) or 1 else v shl 1
            do { val d = n and 31; n = n ushr 5; append(DIGITS[if (n > 0) d or 32 else d]) } while (n > 0)
        }
    }

    /** Code of another file than the component's: its marks say which. */
    fun of(code: String, unit: Unit1): String { val n = files.indexOfFirst { it.first === unit }; return BARE.replace(code) { "\u0001${it.groupValues[1]}:$n\u0002" } }

    fun debug(code: String, unit: Unit1, name: String): String {
        val own = files.indexOfFirst { it.first === unit }
        val used = LinkedHashMap<Int, MutableList<Int>>() // file, positions
        val out = StringBuilder()
        val mappings = StringBuilder()
        var column = 0
        val last = IntArray(4)
        var i = 0
        fun put(text: String) { for (c in text) { out.append(c); if (c == '\n') { mappings.append(';'); column = 0; last[0] = 0 } else column++ } }
        for (m in MARK.findAll(code)) {
            put(code.substring(i, m.range.first))
            i = m.range.last + 1
            val file = m.groupValues[2].toIntOrNull() ?: own
            val (u, g) = files.getOrNull(file) ?: continue
            val pos = g.source(m.groupValues[1].toInt())
            used.getOrPut(file) { ArrayList() }.add(pos)
            val here = intArrayOf(column, used.keys.indexOf(file), u.source.line(pos) - 1, u.source.col(pos) - 1)
            if (mappings.isNotEmpty() && mappings.last() != ';') mappings.append(',')
            for (k in 0..3) mappings.number(here[k] - last[k])
            here.copyInto(last)
        }
        put(code.substring(i))
        val map = linkedMapOf(
            "version" to 3,
            "sources" to used.keys.map { Path.of(files[it].first.source.file).toUri().toString() },
            "sourcesContent" to used.map { (f, at) -> only(files[f].first, at) },
            "names" to emptyList<String>(),
            "mappings" to mappings.toString(),
        )
        return "$out\n//# sourceURL=lyn:///${unit.pkg.replace('.', '/')}/$name.js\n//# sourceMappingURL=data:application/json;charset=utf-8;base64,${Base64.getEncoder().encodeToString(LynJson.stringify(map).toByteArray())}"
    }

    /** The functions that the code came from; the rest of the file is blank, at the same lines and columns. */
    private fun only(u: Unit1, at: List<Int>): String {
        val keep = u.functions.map { u.source.text.lastIndexOf('\n', it.pos)..(it.bodyPos + it.body.length) }.filter { r -> at.any { it in r } }
        return buildString { u.source.text.forEachIndexed { i, c -> append(if (c == '\n' || c == '\r' || keep.any { i in it }) c else ' ') } }
    }
}
