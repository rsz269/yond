package app.yond.cli

/**
 * What is finished is printed once and then belongs to the terminal, which can scroll, search and copy it.
 * Only a few rows at the bottom are drawn again when something changes.
 */
class Screen {
    private var live = emptyList<Row>()
    private var cursorRow = 0
    private var cursorColumn = 0

    /** What to write so that [finished] is added above, and the bottom shows [bottom]. */
    fun update(finished: List<Row>, bottom: List<Row>, row: Int, column: Int, width: Int): String {
        if (finished.isEmpty() && bottom == live && row == cursorRow && column == cursorColumn) return ""
        return buildString {
            append("\u001b[?2026h\u001b[?25l") // all at once, if the terminal can; without the cursor flying around
            append(toTop(width))
            for (each in finished) append(each.render()).append("\r\n")
            bottom.forEachIndexed { i, each -> append(if (i > 0) "\r\n" else "").append(each.render()) }
            up(bottom.lastIndex - row)
            append('\r')
            if (column > 0) append("\u001b[${column}C")
            append("\u001b[?25h\u001b[?2026l")
            live = bottom
            cursorRow = row
            cursorColumn = column
        }
    }

    /** Leaves everything as it is, and the cursor below it. */
    fun leave(width: Int): String = update(emptyList(), listOf(Row("")), 0, 0, width)

    /** Goes to where the bottom begins, and clears from there. In a terminal made narrower, rows have become several. */
    private fun toTop(width: Int) = buildString {
        up(live.take(cursorRow).sumOf { rowsOf(it.width, width) } + if (cursorColumn >= width) cursorColumn / width else 0)
        append("\r\u001b[J")
    }

    private fun rowsOf(columns: Int, width: Int) = maxOf(1, (columns + width - 1) / width)
    private fun StringBuilder.up(rows: Int) { if (rows > 0) append("\u001b[${rows}A") }
}
