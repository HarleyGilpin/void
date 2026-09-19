package content.bot.ai

/**
 * Minimal JSON support for the activity-selection client.
 *
 * The server runtime has no JSON library on its classpath and this is the only thing that needs one,
 * so rather than add a dependency for a single request shape, writing and reading are done here.
 * The reader is deliberately permissive about what it ignores and strict about what it returns:
 * anything unexpected yields null and the caller degrades.
 */
internal object Json {

    /** Serialise [value], which must be a String, Number, Boolean, null, List or Map with String keys. */
    fun write(value: Any?): String = StringBuilder().also { write(it, value) }.toString()

    private fun write(builder: StringBuilder, value: Any?) {
        when (value) {
            null -> builder.append("null")
            is String -> string(builder, value)
            is Boolean, is Int, is Long -> builder.append(value)
            is Double -> builder.append(if (value.isFinite()) value.toString() else "0")
            is Map<*, *> -> {
                builder.append('{')
                var first = true
                for ((key, entry) in value) {
                    if (!first) {
                        builder.append(',')
                    }
                    first = false
                    string(builder, key.toString())
                    builder.append(':')
                    write(builder, entry)
                }
                builder.append('}')
            }
            is Iterable<*> -> {
                builder.append('[')
                var first = true
                for (entry in value) {
                    if (!first) {
                        builder.append(',')
                    }
                    first = false
                    write(builder, entry)
                }
                builder.append(']')
            }
            else -> string(builder, value.toString())
        }
    }

    private fun string(builder: StringBuilder, value: String) {
        builder.append('"')
        for (char in value) {
            when {
                char == '"' -> builder.append("\\\"")
                char == '\\' -> builder.append("\\\\")
                char == '\n' -> builder.append("\\n")
                char == '\r' -> builder.append("\\r")
                char == '\t' -> builder.append("\\t")
                char < ' ' -> builder.append("\\u").append(char.code.toString(16).padStart(4, '0'))
                else -> builder.append(char)
            }
        }
        builder.append('"')
    }

    /** Parse [text] into maps, lists, strings, doubles, booleans and nulls, or null if malformed. */
    fun read(text: String): Any? {
        val reader = Reader(text)
        return try {
            val value = reader.value()
            reader.whitespace()
            if (reader.done()) value else null
        } catch (_: Exception) {
            null
        }
    }

    private class Reader(private val text: String) {
        private var index = 0

        fun done() = index >= text.length

        fun whitespace() {
            while (index < text.length && text[index].isWhitespace()) {
                index++
            }
        }

        fun value(): Any? {
            whitespace()
            check(index < text.length) { "Unexpected end of json." }
            return when (val char = text[index]) {
                '{' -> map()
                '[' -> list()
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (char == '-' || char.isDigit()) number() else throw IllegalArgumentException("Unexpected '$char'.")
            }
        }

        private fun map(): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            index++
            whitespace()
            if (index < text.length && text[index] == '}') {
                index++
                return map
            }
            while (true) {
                whitespace()
                val key = string()
                whitespace()
                expect(':')
                map[key] = value()
                whitespace()
                when (expectOne(',', '}')) {
                    ',' -> continue
                    else -> return map
                }
            }
        }

        private fun list(): List<Any?> {
            val list = mutableListOf<Any?>()
            index++
            whitespace()
            if (index < text.length && text[index] == ']') {
                index++
                return list
            }
            while (true) {
                list.add(value())
                whitespace()
                when (expectOne(',', ']')) {
                    ',' -> continue
                    else -> return list
                }
            }
        }

        private fun string(): String {
            expect('"')
            val builder = StringBuilder()
            while (index < text.length) {
                when (val char = text[index++]) {
                    '"' -> return builder.toString()
                    '\\' -> builder.append(escape())
                    else -> builder.append(char)
                }
            }
            throw IllegalArgumentException("Unterminated string.")
        }

        private fun escape(): Char {
            check(index < text.length) { "Unterminated escape." }
            return when (val char = text[index++]) {
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'b' -> '\b'
                'f' -> '\u000c'
                'u' -> {
                    val code = text.substring(index, index + 4).toInt(16)
                    index += 4
                    code.toChar()
                }
                else -> char
            }
        }

        private fun number(): Double {
            val start = index
            if (text[index] == '-') {
                index++
            }
            while (index < text.length && (text[index].isDigit() || text[index] in ".eE+-")) {
                index++
            }
            return text.substring(start, index).toDouble()
        }

        private fun literal(name: String, value: Any?): Any? {
            check(text.startsWith(name, index)) { "Expected '$name'." }
            index += name.length
            return value
        }

        private fun expect(char: Char) {
            check(index < text.length && text[index] == char) { "Expected '$char'." }
            index++
        }

        private fun expectOne(first: Char, second: Char): Char {
            check(index < text.length) { "Unexpected end of json." }
            val char = text[index]
            check(char == first || char == second) { "Expected '$first' or '$second'." }
            index++
            return char
        }
    }
}
