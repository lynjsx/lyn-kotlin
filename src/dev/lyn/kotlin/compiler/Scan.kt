package dev.lyn.kotlin.compiler

import dev.lyn.LynErrors.CompileError

/** One file's text, and the errors that point into it. */
class Source(val text: String, val file: String) {
    private val starts: IntArray = buildList { add(0); text.forEachIndexed { i, c -> if (c == '\n') add(i + 1) } }.toIntArray()
    fun line(pos: Int): Int { val i = starts.binarySearch(pos.coerceIn(0, text.length)); return if (i >= 0) i + 1 else -i - 1 }
    fun col(pos: Int): Int = pos.coerceIn(0, text.length) - starts[line(pos) - 1] + 1
    fun offset(line: Int, col: Int): Int = (starts[(line - 1).coerceIn(0, starts.size - 1)] + maxOf(0, col - 1)).coerceAtMost(text.length)
    fun lineText(line: Int): String = text.substring(starts[line - 1], if (line < starts.size) starts[line] - 1 else text.length)
    fun fail(pos: Int, message: String): Nothing = throw CompileError(message, file, line(pos), col(pos))
}

enum class Kind { ID, NUMBER, STRING, CHAR, OP, END }

class Token(val kind: Kind, val text: String, val pos: Int, val end: Int, val afterNewline: Boolean) {
    fun op(s: String) = kind == Kind.OP && text == s
    fun id(s: String) = kind == Kind.ID && text == s
    override fun toString() = "$kind $text"
}

/** Kotlin's tokens, as far as finding markup and declarations needs them. It never has to understand an expression. */
class Lexer(val src: Source) {
    private val s = src.text

    /** The position after white space and comments. */
    fun skip(from: Int): Int {
        var i = from
        while (i < s.length) {
            val c = s[i]
            if (c.isWhitespace()) i++
            else if (s.startsWith("//", i)) { while (i < s.length && s[i] != '\n') i++ }
            else if (s.startsWith("/*", i)) i = comment(i)
            else break
        }
        return i
    }

    /** Behind a block comment; Kotlin's nest. */
    private fun comment(from: Int): Int {
        var depth = 0
        var i = from
        while (i < s.length) {
            if (s.startsWith("/*", i)) { depth++; i += 2 }
            else if (s.startsWith("*/", i)) { depth--; i += 2; if (depth == 0) return i }
            else i++
        }
        src.fail(from, "This comment has no end: */ is missing")
    }

    fun next(from: Int): Token {
        val at = skip(from)
        val nl = s.substring(from, at).contains('\n')
        if (at >= s.length) return Token(Kind.END, "", at, at, nl)
        val c = s[at]
        val end: Int
        val kind: Kind
        when {
            c.isLetter() || c == '_' -> { end = word(at); kind = Kind.ID }
            c == '`' -> {
                val e = s.indexOf('`', at + 1)
                if (e < 0) src.fail(at, "This name in back quotes has no end")
                end = e + 1; kind = Kind.ID
            }
            c.isDigit() -> { end = number(at); kind = Kind.NUMBER }
            c == '"' -> { end = string(at); kind = Kind.STRING }
            c == '\'' -> { end = char(at); kind = Kind.CHAR }
            else -> { end = at + (OPS.firstOrNull { s.startsWith(it, at) }?.length ?: 1); kind = Kind.OP }
        }
        return Token(kind, s.substring(at, end), at, end, nl)
    }

    private fun word(from: Int): Int {
        var i = from
        while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_')) i++
        // return@map, this@Card, break@outer: the label belongs to the word
        if (i < s.length && s[i] == '@' && i + 1 < s.length && s.substring(from, i) in LABELLED && (s[i + 1].isLetter() || s[i + 1] == '_')) {
            i++
            while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_')) i++
        }
        return i
    }

    private fun number(from: Int): Int {
        var i = from
        while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_' || (s[i] == '.' && i + 1 < s.length && s[i + 1].isDigit())
                || ((s[i] == '+' || s[i] == '-') && (s[i - 1] == 'e' || s[i - 1] == 'E') && !s.startsWith("0x", from)))) i++
        return i
    }

    private fun char(from: Int): Int {
        var i = from + 1
        while (i < s.length && s[i] != '\'' && s[i] != '\n') i += if (s[i] == '\\') 2 else 1
        if (i >= s.length || s[i] != '\'') src.fail(from, "This character has no closing '")
        return i + 1
    }

    /** Behind a string, whose templates may hold code with strings of their own. */
    fun string(from: Int): Int {
        val raw = s.startsWith("\"\"\"", from)
        var i = from + if (raw) 3 else 1
        while (i < s.length) {
            if (raw && s.startsWith("\"\"\"", i)) {
                i += 3
                while (i < s.length && s[i] == '"') i++
                return i
            }
            if (!raw && s[i] == '"') return i + 1
            if (!raw && s[i] == '\n') break
            if (!raw && s[i] == '\\') { i += 2; continue }
            if (s.startsWith("\${", i)) { i = closing(i + 1) + 1; continue }
            i++
        }
        src.fail(from, "This text has no closing " + if (raw) "\"\"\"" else "\"")
    }

    /** The position of the bracket that closes the one at {@code open}; for code without markup in it. */
    fun closing(open: Int): Int {
        val stack = ArrayDeque<Char>()
        var i = open
        while (true) {
            val t = next(i)
            if (t.kind == Kind.END) src.fail(open, "This ${s[open]} is never closed")
            if (t.kind == Kind.OP && t.text.length == 1) when (val c = t.text[0]) {
                '(', '[', '{' -> stack.addLast(c)
                ')', ']', '}' -> {
                    val o = stack.removeLastOrNull()
                    if (o == null || CLOSES[o] != c) src.fail(t.pos, "This $c closes nothing" + if (o != null) ": ${CLOSES[o]} was expected" else "")
                    if (stack.isEmpty()) return t.pos
                }
            }
            i = t.end
        }
    }

    companion object {
        val CLOSES = mapOf('(' to ')', '[' to ']', '{' to '}')
        private val LABELLED = setOf("return", "break", "continue", "this", "super")
        private val OPS = listOf("===", "!==", "?.", "?:", "::", "->", "++", "--", "+=", "-=", "*=", "/=", "%=", "==", "!=", "<=", ">=", "&&", "||", "..<", "..", "!!", ";;")
    }
}

/** The Kotlin made from a source file: it has the same lines, and {@link #source} says where a place in it came from. */
class Generated(val code: String, private val runs: List<IntArray>) {
    /** The source position of a position in the code; copied text exactly, other code as the place it was written for. */
    fun source(pos: Int): Int {
        var lo = 0
        var hi = runs.size - 1
        while (lo < hi) { val m = (lo + hi + 1) / 2; if (runs[m][0] <= pos) lo = m else hi = m - 1 }
        val r = runs.getOrNull(lo) ?: return 0
        return if (pos < r[0]) 0 else r[1] + minOf(pos - r[0], r[2])
    }

    /** Whether the position is in text copied from the source. */
    fun copied(pos: Int): Boolean = runs.any { it[2] > 0 && pos >= it[0] && pos < it[0] + it[2] }
}

/** Collects the code and where each piece came from: {code position, source position, length copied}. */
class Output(private val src: Source) {
    private val sb = StringBuilder()
    private val runs = ArrayList<IntArray>()
    private var insertAt = -1

    fun copy(from: Int, to: Int) {
        if (to <= from) return
        runs.add(intArrayOf(sb.length, from, to - from))
        sb.append(src.text, from, to)
        runs.add(intArrayOf(sb.length, to, 0))
    }

    /** Code of ours for the source position {@code at}. */
    fun add(code: String, at: Int) {
        if (runs.isEmpty() || runs.last()[1] != at || runs.last()[2] != 0) runs.add(intArrayOf(sb.length, at, 0))
        sb.append(code)
    }

    /** The line breaks of a piece of source that is written another way. */
    fun lines(from: Int, to: Int) { for (i in from until to) if (src.text[i] == '\n') sb.append('\n') }

    /** Where the imports go once all is known. */
    fun markHeader() { insertAt = sb.length }

    fun finish(header: String): Generated {
        val at = maxOf(insertAt, 0)
        sb.insert(at, header)
        for (r in runs) if (r[0] >= at) r[0] += header.length
        return Generated(sb.toString(), runs)
    }
}
