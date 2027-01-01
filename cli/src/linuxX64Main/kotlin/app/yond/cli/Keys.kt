package app.yond.cli

import app.yond.core.clean

sealed interface Key {
    data class Text(val text: String) : Key
    data class Paste(val text: String) : Key
    enum class Special : Key {
        ENTER, NEW_LINE, BACKSPACE, DELETE, LEFT, RIGHT, UP, DOWN, WORD_LEFT, WORD_RIGHT, HOME, END,
        KILL_LINE, KILL_REST, KILL_WORD, ESCAPE, INTERRUPT, END_OF_INPUT, REDRAW,
    }
}

/** Turns the bytes a terminal sends into keys. */
class KeyDecoder {
    private var buffer = ByteArray(0)

    /** Whether something has begun that may or may not go on. If nothing follows soon, call [flush]. */
    val unfinished get() = buffer.isNotEmpty() && !startsWith(PASTE)

    fun decode(bytes: ByteArray): List<Key> {
        buffer += bytes
        return take()
    }

    fun flush(): List<Key> {
        val keys = if (buffer.size == 1 && buffer[0] == ESC) listOf(Key.Special.ESCAPE) else emptyList()
        buffer = ByteArray(0)
        return keys
    }

    private fun startsWith(prefix: ByteArray, at: Int = 0) = buffer.size - at >= prefix.size && prefix.indices.all { buffer[at + it] == prefix[it] }

    private fun take(): List<Key> {
        val keys = ArrayList<Key>()
        var i = 0
        var text = 0 // where text not yet turned into a key begins
        fun text(until: Int) { if (until > text) keys += Key.Text(clean(buffer.decodeToString(text, until))) }
        while (i < buffer.size) {
            val byte = buffer[i].toInt() and 0xff
            if (byte >= 0x20 && byte != 0x7f) {
                val length = when { byte < 0xc0 -> 1; byte < 0xe0 -> 2; byte < 0xf0 -> 3; else -> 4 }
                if (i + length > buffer.size) break
                i += length
                continue
            }
            text(i)
            if (byte != 0x1b) {
                control(byte)?.let(keys::add)
                i++
            } else {
                val (key, end) = escape(i) ?: run {
                    buffer = buffer.copyOfRange(i, buffer.size)
                    return keys
                }
                key?.let(keys::add)
                i = end
            }
            text = i
        }
        text(i)
        buffer = buffer.copyOfRange(i, buffer.size)
        return keys
    }

    private fun control(byte: Int): Key? = when (byte) {
        0x0d -> Key.Special.ENTER
        0x0a -> Key.Special.NEW_LINE // ctrl-J
        0x7f, 0x08 -> Key.Special.BACKSPACE
        0x01 -> Key.Special.HOME
        0x05 -> Key.Special.END
        0x02 -> Key.Special.LEFT
        0x06 -> Key.Special.RIGHT
        0x10 -> Key.Special.UP
        0x0e -> Key.Special.DOWN
        0x15 -> Key.Special.KILL_LINE
        0x0b -> Key.Special.KILL_REST
        0x17 -> Key.Special.KILL_WORD
        0x03 -> Key.Special.INTERRUPT
        0x04 -> Key.Special.END_OF_INPUT
        0x0c -> Key.Special.REDRAW
        else -> null
    }

    /** The key that the escape sequence at [start] means, if any, and where it ends. Null if it is not complete. */
    private fun escape(start: Int): Pair<Key?, Int>? {
        if (startsWith(PASTE, start)) {
            val from = start + PASTE.size
            val end = (from..buffer.size - PASTE_END.size).firstOrNull { startsWith(PASTE_END, it) } ?: return null
            val text = buffer.decodeToString(from, end).replace("\r\n", "\n").replace("\r", "\n")
            return Key.Paste(clean(text)) to end + PASTE_END.size
        }
        val next = buffer.getOrNull(start + 1)?.toInt()?.toChar() ?: return null
        when (next) {
            '\r' -> return Key.Special.NEW_LINE to start + 2 // alt-enter
            'b' -> return Key.Special.WORD_LEFT to start + 2
            'f' -> return Key.Special.WORD_RIGHT to start + 2
            '\u007f' -> return Key.Special.KILL_WORD to start + 2
            '\u001b' -> return Key.Special.ESCAPE to start + 1
            '[', 'O' -> Unit
            else -> return null to start + 2
        }
        var end = start + 2
        while (end < buffer.size && buffer[end] !in 0x40..0x7e) end++
        if (end >= buffer.size) return null
        val parameters = buffer.decodeToString(start + 2, end)
        val word = parameters.endsWith(";5") || parameters.endsWith(";3") // ctrl, alt
        val key = when (buffer[end].toInt().toChar()) {
            'A' -> Key.Special.UP
            'B' -> Key.Special.DOWN
            'C' -> if (word) Key.Special.WORD_RIGHT else Key.Special.RIGHT
            'D' -> if (word) Key.Special.WORD_LEFT else Key.Special.LEFT
            'H' -> Key.Special.HOME
            'F' -> Key.Special.END
            '~' -> when (parameters) {
                "1", "7" -> Key.Special.HOME
                "4", "8" -> Key.Special.END
                "3" -> Key.Special.DELETE
                else -> null
            }
            else -> null
        }
        return key to end + 1
    }

    private companion object {
        const val ESC: Byte = 0x1b
        val PASTE = "\u001b[200~".encodeToByteArray()
        val PASTE_END = "\u001b[201~".encodeToByteArray()
    }
}
