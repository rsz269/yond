package app.yond.core

/** Text with styles for parts of it, which may overlap. */
data class Styled(val text: String, val spans: List<Span> = emptyList())

/** From [start] until [end]. A link has a [url]. */
data class Span(val start: Int, val end: Int, val style: Style, val url: String? = null)

enum class Style { BOLD, ITALIC, CODE, STRIKE, LINK }

/** Where a block goes: inside so many quotes, [indent] columns in. The first block of a list item has its [marker]. */
data class Place(val quotes: Int = 0, val indent: Int = 0, val marker: String? = null) {
    val inList get() = indent > 0 || marker != null
}

/**
 * A piece of a document that can be shown by itself. Lists and quotes are not blocks, but [places][Place] of them,
 * so that a document is a flat list, of which only the last block changes when text is added.
 */
sealed interface Block {
    val place: Place

    data class Paragraph(override val place: Place, val text: Styled) : Block
    data class Heading(override val place: Place, val level: Int, val text: Styled) : Block
    data class Code(override val place: Place, val language: String, val code: String) : Block

    /** The first row is the header. All rows are as long as it. */
    data class Table(override val place: Place, val rows: List<List<Styled>>, val alignments: List<Alignment>) : Block
    data class Rule(override val place: Place) : Block
}

enum class Alignment { LEFT, CENTER, RIGHT }

/**
 * Markdown as agents write it: CommonMark with GitHub's tables, strikethrough, task lists and bare links, less what
 * they do not use (HTML, link references, underlined headings) and with more patience for lists indented too little.
 * Line breaks stay, since agents do not break lines only to keep them short.
 */
object Markdown {
    fun parse(text: String): List<Block> = ArrayList<Block>().also { BlockParser(it).parse(text.split("\n"), Place(), 0) }
}

private class BlockParser(private val blocks: MutableList<Block>) {
    private val fence = Regex(" {0,3}(`{3,}|~{3,}) *([^`]*)")
    private val heading = Regex(" {0,3}(#{1,6})(?: +(.*))?")
    private val item = Regex("( *)([-*+]|\\d{1,9}[.)])( +|$)(.*)")
    private val delimiter = Regex(":?-+:?")
    private val task = Regex("\\[([ xX])] +(.*)")

    fun parse(lines: List<String>, outer: Place, depth: Int) {
        var place = outer
        fun add(block: Block) {
            blocks += block
            place = place.copy(marker = null) // only the first has it
        }
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.isBlank()) {
                i++
                continue
            }
            val fenced = fence.matchEntire(line)
            val listed = if (depth < MAX_DEPTH) item.matchEntire(line) else null
            if (fenced != null) {
                val indent = line.indent()
                val (mark, info) = fenced.destructured
                val end = (i + 1 until lines.size).firstOrNull { isClosing(lines[it], mark) } ?: lines.size
                // The last line of a text that goes on is empty so far.
                val last = if (end == lines.size && end > i + 1 && lines[end - 1].isEmpty()) end - 1 else end
                if (place.marker != null) add(Block.Paragraph(place, Styled("")))
                add(Block.Code(place, info.trim().substringBefore(" "), lines.subList(i + 1, last).joinToString("\n") { it.unindent(indent) }))
                i = end + 1
            } else if (isRule(line)) {
                add(Block.Rule(place))
                i++
            } else if (heading.matches(line)) {
                val (marks, text) = heading.matchEntire(line)!!.destructured
                val end = text.trimEnd().trimEnd('#')
                add(Block.Heading(place, marks.length, inline(if (end.isEmpty() || end.endsWith(" ")) end.trim() else text.trim())))
                i++
            } else if (depth < MAX_DEPTH && isQuote(line)) {
                val inside = ArrayList<String>()
                while (i < lines.size && (isQuote(lines[i]) || (inside.last().isNotBlank() && continues(lines[i])))) {
                    inside += if (isQuote(lines[i])) lines[i].trimStart().substring(1).removePrefix(" ") else lines[i]
                    i++
                }
                parse(inside, place.copy(quotes = place.quotes + 1), depth + 1)
                place = place.copy(marker = null)
            } else if (listed != null) {
                i = listItem(lines, i, listed, place, depth)
                place = place.copy(marker = null)
            } else if (line.indent() >= 4) {
                var end = i
                while (end < lines.size && (lines[end].isBlank() || lines[end].indent() >= 4)) end++
                if (place.marker != null) add(Block.Paragraph(place, Styled("")))
                add(Block.Code(place, "", lines.subList(i, end).dropLastWhile { it.isBlank() }.joinToString("\n") { it.unindent(4) }))
                i = end
            } else if (isTable(lines, i)) {
                var end = i + 2
                while (end < lines.size && lines[end].isNotBlank() && '|' in lines[end]) end++
                add(table(place, lines.subList(i, end)))
                i = end
            } else {
                var end = i + 1
                while (end < lines.size && continues(lines[end]) && !isTable(lines, end)) end++
                add(Block.Paragraph(place, inline(lines.subList(i, end).joinToString("\n") { it.trimStart() })))
                i = end
            }
        }
    }

    /** Returns where it ends. */
    private fun listItem(lines: List<String>, start: Int, match: MatchResult, outer: Place, depth: Int): Int {
        val (indentation, mark, space, rest) = match.destructured
        val content = indentation.length + mark.length + if (space.length in 1..4) space.length else 1
        val inside = ArrayList<String>()
        val done = task.matchEntire(rest)
        inside += done?.groupValues?.get(2) ?: if (space.length > 4) space.substring(1) + rest else rest
        var i = start + 1
        while (i < lines.size) {
            val line = lines[i]
            val indent = line.indent()
            val belongs = line.isBlank() || indent >= content ||
                (indent >= indentation.length + 2 && item.matches(line)) || // a list in the list, indented too little
                (inside.last().isNotBlank() && !fence.matches(inside.last()) && !item.matches(line) && continues(line))
            if (!belongs) break
            inside += line.unindent(minOf(content, if (item.matches(line)) indent else content))
            i++
        }
        val marker = when {
            done != null -> if (done.groupValues[1] == " ") "☐" else "☑"
            mark.length == 1 -> "•"
            else -> mark
        }
        val place = Place(outer.quotes, outer.indent + marker.length + 1, marker)
        // A marker stands to the left of its block's indentation.
        if (inside.all { it.isBlank() }) blocks += Block.Paragraph(place, Styled("")) else parse(inside, place, depth + 1)
        return i
    }

    /** Whether a line goes on with the paragraph before it. */
    private fun continues(line: String): Boolean {
        if (line.isBlank() || fence.matches(line) || isRule(line) || heading.matches(line) || isQuote(line)) return false
        val (_, mark, _, rest) = item.matchEntire(line)?.destructured ?: return true
        return rest.isBlank() || (mark.length > 1 && mark.dropLast(1) != "1" && line.indent() < 2)
    }

    private fun isRule(line: String): Boolean {
        val marks = line.filter { it != ' ' }
        return marks.length >= 3 && marks[0] in "-*_" && marks.all { it == marks[0] } && line.indent() <= 3
    }

    private fun isQuote(line: String) = line.indent() <= 3 && line.trimStart().startsWith(">")

    private fun isClosing(line: String, mark: String): Boolean {
        val text = line.trim()
        return line.indent() <= 3 && text.length >= mark.length && text.all { it == mark[0] }
    }

    private fun isTable(lines: List<String>, i: Int) = i + 1 < lines.size && '|' in lines[i] && '-' in lines[i + 1] && '|' in lines[i + 1] &&
        cells(lines[i + 1]).let { found -> found.all { delimiter.matches(it) } && found.size == cells(lines[i]).size }

    private fun table(place: Place, lines: List<String>): Block.Table {
        val alignments = cells(lines[1]).map {
            if (!it.endsWith(":")) Alignment.LEFT else if (it.startsWith(":")) Alignment.CENTER else Alignment.RIGHT
        }
        val rows = (listOf(lines[0]) + lines.drop(2)).map { line ->
            val cells = cells(line)
            List(alignments.size) { inline(cells.getOrElse(it) { "" }) }
        }
        return Block.Table(place, rows, alignments)
    }

    private fun cells(line: String): List<String> {
        val cells = ArrayList<String>()
        val cell = StringBuilder()
        val text = line.trim().removePrefix("|")
        for ((i, char) in text.withIndex()) {
            if (char != '|') cell.append(char) else if (i > 0 && text[i - 1] == '\\') cell[cell.length - 1] = '|' else {
                cells += cell.trim().toString()
                cell.clear()
            }
        }
        if (cell.isNotBlank()) cells += cell.trim().toString()
        return cells
    }

    private fun String.indent(): Int = indexOfFirst { it != ' ' }.let { if (it < 0) length else it }
    private fun String.unindent(columns: Int) = substring(minOf(columns, indent()))

    private companion object {
        const val MAX_DEPTH = 16
    }
}

private fun inline(text: String): Styled = if (text.none { it in "\\`*_~[<&\n" || it == ':' }) Styled(text) else InlineParser(text).parse()

/** The delimiter algorithm from the CommonMark specification. */
private class InlineParser(private val source: String) {
    /** Plain text, or a run of delimiters of which some may yet turn out to be styles and go. */
    private class Piece(var text: String, val canOpen: Boolean = false, var canClose: Boolean = false) {
        val length = text.length
        val isRun = canOpen || canClose
        var active = isRun
    }

    private class Bracket(val piece: Int, val image: Boolean)
    private class Mark(val from: Int, val to: Int, val style: Style, val url: String? = null) // the pieces between these

    private val pieces = ArrayList<Piece>()
    private val marks = ArrayList<Mark>()
    private val brackets = ArrayList<Bracket>()
    private val plain = StringBuilder()
    private val unclosed = HashSet<Int>() // lengths of backtick runs that no longer occur
    private var i = 0

    fun parse(): Styled {
        while (i < source.length) step()
        flush()
        emphasize(0)
        val text = StringBuilder()
        val starts = IntArray(pieces.size + 1)
        pieces.forEachIndexed { index, piece ->
            starts[index] = text.length
            text.append(piece.text)
        }
        starts[pieces.size] = text.length
        // The inner ones were found first.
        val spans = marks.asReversed().map { Span(starts[it.from + 1], starts[it.to], it.style, it.url) }.filter { it.start < it.end }
        return Styled(text.toString(), spans.sortedWith(compareBy({ it.start }, { -it.end })))
    }

    private fun step() {
        when (val char = source[i]) {
            '\\' -> {
                val next = source.getOrNull(i + 1)
                if (next == '\n') plain.append('\n') else if (next != null && next in ESCAPABLE) plain.append(next) else plain.append("\\").also { i-- }
                i += 2
            }
            '\n' -> {
                while (plain.endsWith(' ')) plain.setLength(plain.length - 1)
                plain.append('\n')
                i++
            }
            '`' -> code()
            '*', '_', '~' -> run(char)
            '!' -> if (source.startsWith("![", i)) open(image = true) else literal()
            '[' -> open(image = false)
            ']' -> close()
            '<' -> {
                val end = source.indexOf('>', i).takeIf { it in i..i + MAX_URL } ?: -1
                val inside = if (end < 0) "" else source.substring(i + 1, end)
                when {
                    isUrl(inside) && inside.none { it.isWhitespace() } -> link(inside).also { i = end + 1 }
                    inside.trim().trimEnd('/', ' ').lowercase() == "br" -> plain.append('\n').also { i = end + 1 }
                    else -> literal()
                }
            }
            '&' -> {
                val entity = ENTITIES.keys.find { source.startsWith(it, i) }
                if (entity == null) literal() else plain.append(ENTITIES[entity]).also { i += entity.length }
            }
            'h' -> if (isUrl(source, i) && source.getOrNull(i - 1)?.isLetterOrDigit() != true && brackets.isEmpty()) bareLink() else literal()
            else -> literal()
        }
    }

    private fun literal() { plain.append(source[i++]) }

    private fun flush() {
        if (plain.isNotEmpty()) pieces += Piece(plain.toString())
        plain.clear()
    }

    /** Adds text as a piece of its own, with a style. */
    private fun styled(text: String, style: Style, url: String? = null) {
        flush()
        // Marks go from piece to piece, so there has to be one before and after.
        pieces += Piece("")
        pieces += Piece(text)
        pieces += Piece("")
        marks += Mark(pieces.size - 3, pieces.size - 1, style, url)
    }

    private fun code() {
        val length = runLength('`')
        var end = i + length
        if (length !in unclosed) {
            while (true) {
                end = source.indexOf('`', end)
                if (end < 0) break
                val found = runLength('`', end)
                if (found == length) {
                    val text = source.substring(i + length, end).replace('\n', ' ')
                    val padded = text.length > 2 && text.startsWith(" ") && text.endsWith(" ") && text.isNotBlank()
                    styled(if (padded) text.substring(1, text.length - 1) else text, Style.CODE)
                    i = end + length
                    return
                }
                end += found
            }
            unclosed += length
        }
        plain.append(source, i, i + length)
        i += length
    }

    private fun run(char: Char) {
        val length = runLength(char)
        val before = source.getOrNull(i - 1) ?: ' '
        val after = source.getOrNull(i + length) ?: ' '
        val left = !after.isWhitespace() && (!after.isPunctuation() || before.isWhitespace() || before.isPunctuation())
        val right = !before.isWhitespace() && (!before.isPunctuation() || after.isWhitespace() || after.isPunctuation())
        val open = if (char == '_') left && (!right || before.isPunctuation()) else left
        val close = if (char == '_') right && (!left || after.isPunctuation()) else right
        flush()
        pieces += if (char == '~' && length != 2) Piece("~".repeat(length)) else Piece(char.toString().repeat(length), open, close)
        i += length
    }

    private fun runLength(char: Char, at: Int = i): Int {
        var end = at
        while (end < source.length && source[end] == char) end++
        return end - at
    }

    private fun open(image: Boolean) {
        flush()
        brackets += Bracket(pieces.size, image)
        pieces += Piece(if (image) "![" else "[")
        i += if (image) 2 else 1
    }

    private fun close() {
        val bracket = brackets.removeLastOrNull() ?: return literal()
        val (url, end) = target(i + 1) ?: return literal()
        flush()
        emphasize(bracket.piece + 1)
        pieces[bracket.piece].text = ""
        val text = pieces.subList(bracket.piece, pieces.size).joinToString("") { it.text }
        pieces += Piece(if (text.isBlank()) url else "")
        pieces += Piece("")
        marks += Mark(bracket.piece, pieces.size - 1, Style.LINK, url)
        if (pretends(text, url)) plain.append(" ($url)")
        if (!bracket.image) brackets.clear() // no links in links
        i = end
    }

    /** The address in parentheses at [start], and where they end. */
    private fun target(start: Int): Pair<String, Int>? {
        if (source.getOrNull(start) != '(') return null
        var at = start + 1
        while (source.getOrNull(at)?.isWhitespace() == true) at++
        val url: String
        if (source.getOrNull(at) == '<') {
            val end = source.indexOf('>', at).takeIf { it in at..at + MAX_URL } ?: return null
            url = source.substring(at + 1, end)
            at = end + 1
        } else {
            val from = at
            var depth = 0
            while (at < source.length && !source[at].isWhitespace() && at - from < MAX_URL) {
                if (source[at] == '(') depth++
                if (source[at] == ')' && depth-- == 0) break
                at++
            }
            url = source.substring(from, at)
        }
        while (source.getOrNull(at)?.isWhitespace() == true) at++
        val quote = source.getOrNull(at)
        if (quote == '"' || quote == '\'') { // a title
            at = source.indexOf(quote, at + 1).takeIf { it > 0 } ?: return null
            at++
            while (source.getOrNull(at)?.isWhitespace() == true) at++
        }
        return if (source.getOrNull(at) == ')') url to at + 1 else null
    }

    private fun bareLink() {
        var end = i
        while (end < source.length && !source[end].isWhitespace() && source[end] !in "<>`|\"") end++
        while (source[end - 1] in ".,;:!?'*_~]" || (source[end - 1] == ')' && source.substring(i, end).let { url -> url.count { it == ')' } > url.count { it == '(' } })) end--
        link(source.substring(i, end))
        i = end
    }

    private fun link(url: String) = styled(url, Style.LINK, url)

    /** Turns the delimiter runs from piece [bottom] on into styles, as far as they match. */
    private fun emphasize(bottom: Int) {
        val limits = HashMap<String, Int>() // where there is no opener for a kind of closer before
        var index = bottom
        while (index < pieces.size) {
            val closer = pieces[index]
            if (!closer.active || !closer.canClose || closer.text.isEmpty()) {
                index++
                continue
            }
            val char = closer.text[0]
            val kind = "$char${closer.canOpen}${closer.length % 3}"
            val limit = limits[kind] ?: bottom
            val found = (index - 1 downTo limit).firstOrNull {
                val opener = pieces[it]
                opener.active && opener.canOpen && opener.text.isNotEmpty() && opener.text[0] == char &&
                    !((opener.canClose || closer.canOpen) && (opener.length + closer.length) % 3 == 0 && (opener.length % 3 != 0 || closer.length % 3 != 0))
            }
            if (found == null) {
                limits[kind] = index
                if (!closer.canOpen) closer.active = false
                index++
                continue
            }
            val opener = pieces[found]
            val used = if (opener.text.length >= 2 && closer.text.length >= 2) 2 else 1
            opener.text = opener.text.dropLast(used)
            closer.text = closer.text.drop(used)
            marks += Mark(found, index, if (char == '~') Style.STRIKE else if (used == 2) Style.BOLD else Style.ITALIC)
            for (between in found + 1 until index) pieces[between].active = false
        }
        for (each in bottom until pieces.size) pieces[each].active = false
    }

    private companion object {
        const val MAX_URL = 4000
        const val ESCAPABLE = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~"
        val ENTITIES = mapOf("&amp;" to "&", "&lt;" to "<", "&gt;" to ">", "&quot;" to "\"", "&#39;" to "'", "&nbsp;" to "\u00a0")
        val DOMAIN = Regex("(?:[a-z][a-z0-9+.-]*://)?(?:[^/@\\s]*@)?((?:[a-z0-9-]+\\.)+[a-z]{2,}|\\d+\\.\\d+\\.\\d+\\.\\d+)(?:[:/?#].*)?", RegexOption.IGNORE_CASE)

        fun isUrl(text: String, at: Int = 0) = text.startsWith("https://", at) || text.startsWith("http://", at)
        fun Char.isPunctuation() = !isLetterOrDigit() && !isWhitespace()

        /** Whether a link's text is the address of another place than where it leads. */
        fun pretends(text: String, url: String): Boolean {
            if (!isUrl(url.lowercase())) return false
            val shown = DOMAIN.matchEntire(text.trim())?.groupValues?.get(1)?.lowercase() ?: return false
            val real = DOMAIN.matchEntire(url)?.groupValues?.get(1)?.lowercase() ?: return true
            return shown.removePrefix("www.") != real.removePrefix("www.")
        }
    }
}
