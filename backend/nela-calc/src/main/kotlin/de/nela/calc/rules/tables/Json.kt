package de.nela.calc.rules.tables

import java.math.BigDecimal

/**
 * A small, strict JSON reader for the rule tables (design decision N4: legal tables as versioned
 * data files). nela-calc may not depend on a JSON library (N3), and the tables are simple, so this
 * reads exactly RFC 8259 JSON into Kotlin values: Map, List, String, BigDecimal, Boolean, null.
 * Numbers are read as BigDecimal, never as floating point.
 */
internal object Json {
    fun parse(text: String): Any? {
        val reader = Reader(text)
        val value = reader.value()
        reader.skipWhitespace()
        reader.expectEnd()
        return value
    }

    private class Reader(
        private val s: String,
    ) {
        private var i = 0

        fun value(): Any? {
            skipWhitespace()
            if (i >= s.length) fail("unexpected end")
            return when (val c = s[i]) {
                '{' -> obj()
                '[' -> array()
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c.isDigit()) number() else fail("unexpected '$c'")
            }
        }

        private fun obj(): Map<String, Any?> {
            val result = LinkedHashMap<String, Any?>()
            i++
            skipWhitespace()
            if (peek() == '}') return result.also { i++ }
            while (true) {
                skipWhitespace()
                if (peek() != '"') fail("expected a key")
                val key = string()
                if (key in result) fail("duplicate key '$key'")
                skipWhitespace()
                expect(':')
                result[key] = value()
                skipWhitespace()
                when (next()) {
                    ',' -> continue
                    '}' -> return result
                    else -> fail("expected ',' or '}'")
                }
            }
        }

        private fun array(): List<Any?> {
            val result = mutableListOf<Any?>()
            i++
            skipWhitespace()
            if (peek() == ']') return result.also { i++ }
            while (true) {
                result += value()
                skipWhitespace()
                when (next()) {
                    ',' -> continue
                    ']' -> return result
                    else -> fail("expected ',' or ']'")
                }
            }
        }

        private fun string(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) fail("unterminated string")
                val c = s[i++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> sb.append(escape())
                    c < ' ' -> fail("control character in string")
                    else -> sb.append(c)
                }
            }
        }

        private fun escape(): Char =
            when (val c = next()) {
                '"', '\\', '/' -> {
                    c
                }

                'b' -> {
                    '\b'
                }

                'f' -> {
                    '\u000C'
                }

                'n' -> {
                    '\n'
                }

                'r' -> {
                    '\r'
                }

                't' -> {
                    '\t'
                }

                'u' -> {
                    if (i + 4 > s.length) fail("bad unicode escape")
                    val hex = s.substring(i, i + 4)
                    i += 4
                    hex.toIntOrNull(16)?.toChar() ?: fail("bad unicode escape")
                }

                else -> {
                    fail("bad escape '\\$c'")
                }
            }

        private fun number(): BigDecimal {
            val start = i
            if (peek() == '-') i++
            while (i < s.length && (s[i].isDigit() || s[i] in ".eE+-")) i++
            val text = s.substring(start, i)
            if (!NUMBER.matches(text)) fail("bad number '$text'")
            return BigDecimal(text)
        }

        private fun literal(
            word: String,
            value: Any?,
        ): Any? {
            if (!s.startsWith(word, i)) fail("expected $word")
            i += word.length
            return value
        }

        fun skipWhitespace() {
            while (i < s.length && s[i] in " \t\r\n") i++
        }

        fun expectEnd() {
            if (i != s.length) fail("trailing content")
        }

        private fun peek(): Char? = s.getOrNull(i)

        private fun next(): Char = s.getOrNull(i++) ?: fail("unexpected end")

        private fun expect(c: Char) {
            if (next() != c) fail("expected '$c'")
        }

        private fun fail(message: String): Nothing = throw IllegalArgumentException("Invalid rule table JSON at offset $i: $message")

        companion object {
            private val NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
        }
    }
}
