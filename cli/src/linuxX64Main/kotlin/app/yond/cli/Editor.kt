package app.yond.cli

/** The text being written, and the cursor in it. */
class Editor {
    var text = ""
        private set
    private var cursor = 0
    private val sent = ArrayList<String>()
    private var recalled = 0 // index in `sent`; its size when not looking back
    private var draft = ""

    fun set(new: String) {
        text = new
        cursor = new.length
    }

    /** Returns the text and starts a new one. */
    fun take(): String {
        val taken = text
        sent += taken
        recalled = sent.size
        set("")
        return taken
    }

    fun insert(new: String) {
        text = text.substring(0, cursor) + new + text.substring(cursor)
        cursor += new.length
    }

    fun press(key: Key.Special) {
        when (key) {
            Key.Special.NEW_LINE -> insert("\n")
            Key.Special.BACKSPACE -> cut(left(), cursor)
            Key.Special.DELETE -> cut(cursor, right())
            Key.Special.LEFT -> cursor = left()
            Key.Special.RIGHT -> cursor = right()
            Key.Special.WORD_LEFT -> cursor = wordLeft()
            Key.Special.WORD_RIGHT -> {
                while (cursor < text.length && text[cursor].isWhitespace()) cursor++
                while (cursor < text.length && !text[cursor].isWhitespace()) cursor++
            }
            Key.Special.HOME -> cursor = lineStart()
            Key.Special.END -> cursor = lineEnd()
            Key.Special.KILL_LINE -> cut(lineStart(), cursor)
            Key.Special.KILL_REST -> cut(cursor, lineEnd())
            Key.Special.KILL_WORD -> cut(wordLeft(), cursor)
            Key.Special.UP -> if (lineStart() > 0) moveTo(lineStart() - 1) else recall(-1)
            Key.Special.DOWN -> if (lineEnd() < text.length) moveTo(text.indexOf('\n', lineEnd() + 1).let { if (it < 0) text.length else it }) else recall(+1)
            else -> Unit
        }
    }

    /** To the line that ends at [end], as far from its start as we are now. */
    private fun moveTo(end: Int) {
        val column = cursor - lineStart()
        val start = text.lastIndexOf('\n', end - 1) + 1
        cursor = minOf(start + column, end)
        if (cursor in 1..<text.length && text[cursor].isLowSurrogate()) cursor--
    }

    private fun recall(step: Int) {
        val index = recalled + step
        if (index !in 0..sent.size) return
        if (recalled == sent.size) draft = text
        recalled = index
        set(if (index == sent.size) draft else sent[index])
    }

    private fun cut(from: Int, to: Int) {
        text = text.removeRange(from, to)
        cursor = from
    }

    // Together with what combines with it.
    private fun left(): Int {
        var i = cursor
        while (i > 0) {
            i -= if (i > 1 && text[i - 1].isLowSurrogate() && text[i - 2].isHighSurrogate()) 2 else 1
            if (columnsAt(i) > 0) break
        }
        return i
    }

    private fun right(): Int {
        var i = cursor
        while (i < text.length) {
            i += if (text[i].isHighSurrogate() && i + 1 < text.length) 2 else 1
            if (i == text.length || columnsAt(i) > 0) break
        }
        return i
    }

    private fun columnsAt(i: Int): Int =
        columnsOf(if (text[i].isHighSurrogate() && i + 1 < text.length) Char.toCodePoint(text[i], text[i + 1]) else text[i].code)

    private fun wordLeft(): Int {
        var i = cursor
        while (i > 0 && text[i - 1].isWhitespace()) i--
        while (i > 0 && !text[i - 1].isWhitespace()) i--
        return i
    }

    private fun lineStart() = if (cursor == 0) 0 else text.lastIndexOf('\n', cursor - 1) + 1
    private fun lineEnd() = text.indexOf('\n', cursor).let { if (it < 0) text.length else it }

    class Layout(val rows: List<Row>, val cursorRow: Int, val cursorColumn: Int)

    /** At most [height] rows, those around the cursor. */
    fun layout(width: Int, height: Int): Layout {
        val rows = ArrayList<Row>()
        val row = StringBuilder(PROMPT)
        var used = PROMPT.length
        var cursorRow = 0
        var cursorColumn = 0
        fun next() {
            rows += Row(row.toString())
            row.clear().append(" ".repeat(PROMPT.length))
            used = PROMPT.length
        }
        fun mark() {
            cursorRow = rows.size
            cursorColumn = used
        }
        text.forEachCharacter { start, end, columns ->
            if (text[start] != '\n' && used + columns > width - 1) next() // leaves a column for the cursor
            if (start == cursor) mark()
            if (text[start] == '\n') next() else {
                row.append(text, start, end)
                used += columns
            }
        }
        if (cursor == text.length) mark()
        rows += Row(row.toString())
        val top = (cursorRow - height + 1).coerceAtLeast(0)
        return Layout(rows.subList(top, minOf(rows.size, top + height)), cursorRow - top, cursorColumn)
    }

    private companion object {
        const val PROMPT = "› "
    }
}
