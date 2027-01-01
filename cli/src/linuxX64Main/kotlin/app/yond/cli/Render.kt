package app.yond.cli

import app.yond.core.Alignment
import app.yond.core.Block
import app.yond.core.Styled
import app.yond.core.Style

/** One block of Markdown, all of it in [style] besides its own. Of code, only the lines from [from] until [until]. */
fun render(block: Block, width: Int, style: String = "", from: Int = 0, until: Int = Int.MAX_VALUE): List<Row> {
    val place = block.place
    val margin = "│ ".repeat(minOf(place.quotes, 4)) + " ".repeat(minOf(place.indent, width / 3))
    val marker = place.marker?.let { "$it " }.orEmpty()
    val first = margin.dropLast(marker.length) + marker
    val rest = margin.padEnd(first.length)
    return when (block) {
        is Block.Paragraph -> wrap(block.text.text, width, first, rest, style, marks(block.text))
        is Block.Heading -> wrap(block.text.text, width, first, rest, style + if (block.level <= 2) BOLD + UNDERLINE else BOLD, marks(block.text))
        is Block.Code -> block.code.split("\n").let { it.subList(minOf(from, it.size), minOf(until, it.size)) }
            .flatMap { wrap(it, width, "$rest  ", "$rest  ", style + YELLOW, words = false) }
        is Block.Rule -> listOf(Row(first + "─".repeat(maxOf(3, minOf(40, width - first.length))), DIM))
        is Block.Table -> table(block, width, first, rest, style)
    }
}

private fun marks(text: Styled, shift: Int = 0) = text.spans.map {
    val look = when (it.style) {
        Style.BOLD -> BOLD
        Style.ITALIC -> ITALIC
        Style.CODE -> YELLOW
        Style.STRIKE -> STRIKE
        Style.LINK -> UNDERLINE
    }
    Row.Mark(it.start + shift, it.end + shift, look, it.url)
}

private fun table(table: Block.Table, width: Int, first: String, rest: String, style: String): List<Row> {
    val rows = table.rows.map { row -> row.map { it.copy(text = it.text.replace('\n', ' ')) } }
    val widths = table.alignments.indices.map { column -> rows.maxOf { it[column].text.columns() } }
    if (rest.length + widths.sum() + GAP * (widths.size - 1) > width) return list(rows, width, first, rest, style)
    val lines = rows.mapIndexed { i, row ->
        val text = StringBuilder(if (i == 0) first else rest)
        val marks = ArrayList<Row.Mark>()
        for ((column, cell) in row.withIndex()) {
            val space = widths[column] - cell.text.columns()
            val before = when (table.alignments[column]) {
                Alignment.LEFT -> 0
                Alignment.CENTER -> space / 2
                Alignment.RIGHT -> space
            }
            text.append(" ".repeat(before))
            marks += marks(cell, text.length)
            text.append(cell.text).append(" ".repeat(space - before + if (column < row.lastIndex) GAP else 0))
        }
        Row(text.toString().trimEnd(), if (i == 0) style + BOLD else style, marks)
    }
    val line = Row(rest + widths.joinToString(" ".repeat(GAP)) { "─".repeat(it) }, DIM)
    return listOf(lines[0], line) + lines.drop(1)
}

/** A table too wide for the screen: row by row, each cell with its column's name. */
private fun list(rows: List<List<Styled>>, width: Int, first: String, rest: String, style: String): List<Row> =
    rows.drop(1).ifEmpty { rows }.flatMapIndexed { i, row ->
        val lines = row.zip(rows[0]).filter { it.first.text.isNotEmpty() }.flatMapIndexed { column, (cell, name) ->
            val label = if (rows.size > 1 && name.text.isNotEmpty()) "${name.text}: " else ""
            val marks = listOf(Row.Mark(0, label.length, BOLD)) + marks(cell, label.length)
            wrap(label + cell.text, width, if (i == 0 && column == 0) first else rest, rest, style, marks)
        }
        if (i > 0) listOf(Row("")) + lines else lines
    }

private const val GAP = 2
