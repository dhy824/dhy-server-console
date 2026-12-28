package cn.zzmllk.amadeus.updates

import org.json.JSONObject
import org.json.JSONTokener

/**
 * Validate the original text before JSONObject can collapse duplicate names or
 * stop after the first object. Keep number and string conversion in org.json.
 */
internal object UpdateJson {
    private val number = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")
    private const val MAX_DEPTH = 64

    fun parse(text: String): JSONObject {
        Scanner(text).document()
        return JSONObject(text)
    }

    private class Scanner(private val text: String) {
        private var offset = 0
        private val current get() = text.getOrNull(offset)
        private fun invalid(): Nothing = error("更新数据格式无法核实，请核对原任务，勿重复提交。")

        private fun space() {
            while (offset < text.length && text[offset] in " \t\r\n") offset++
        }

        private fun take(c: Char): Boolean {
            if (current != c) return false
            offset++
            return true
        }

        fun document() {
            space()
            if (current != '{') invalid()
            value(0)
            space()
            if (offset != text.length) invalid()
        }

        private fun value(depth: Int) {
            space()
            when (current) {
                '{', '[' -> {
                    if (depth >= MAX_DEPTH) invalid()
                    val keys = if (current == '{') HashSet<String>() else null
                    val end = if (keys == null) ']' else '}'
                    offset++
                    space()
                    if (take(end)) return
                    do {
                        if (keys != null) {
                            space()
                            val start = offset
                            string()
                            // Decode escapes before comparing names. A separate set
                            // per object allows repeated names in sibling objects.
                            val key = JSONTokener(text.substring(start, offset)).nextValue() as? String ?: invalid()
                            if (!keys.add(key)) invalid()
                            space()
                            if (!take(':')) invalid()
                        }
                        value(depth + 1)
                        space()
                    } while (take(','))
                    if (!take(end)) invalid()
                }
                '"' -> string()
                't' -> literal("true")
                'f' -> literal("false")
                'n' -> literal("null")
                else -> offset = number.matchAt(text, offset)?.range?.last?.plus(1) ?: invalid()
            }
        }

        private fun literal(value: String) {
            if (!text.startsWith(value, offset)) invalid()
            offset += value.length
        }

        private fun string() {
            if (!take('"')) invalid()
            while (offset < text.length) {
                val c = text[offset++]
                if (c == '"') return
                if (c < ' ') invalid()
                if (c != '\\') continue
                if (offset == text.length) invalid()
                when (text[offset++]) {
                    '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                    'u' -> repeat(4) {
                        if (offset == text.length || text[offset++] !in "0123456789abcdefABCDEF") invalid()
                    }
                    else -> invalid()
                }
            }
            invalid()
        }
    }
}
