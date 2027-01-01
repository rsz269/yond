package app.yond.cli

/** One line on the screen: plain text, how all of it looks, and how parts of it do. */
data class Row(val text: String, val style: String = "", val marks: List<Mark> = emptyList()) {
    data class Mark(val start: Int, val end: Int, val style: String, val url: String? = null)

    val width get() = text.columns()

    fun indented(by: String) = copy(text = by + text, marks = marks.map { it.copy(start = it.start + by.length, end = it.end + by.length) })

    fun render(): String {
        if (style.isEmpty() && marks.isEmpty()) return text
        val cuts = (marks.flatMap { listOf(it.start, it.end) } + 0 + text.length).distinct().sorted()
        return buildString {
            for ((start, end) in cuts.zipWithNext()) {
                val here = marks.filter { it.start <= start && it.end >= end }
                val url = here.firstNotNullOfOrNull { it.url }?.let(::safeUrl)
                val look = style + here.joinToString("") { it.style }
                if (url != null) append("\u001b]8;;$url\u001b\\")
                append(look).append(text, start, end)
                if (look.isNotEmpty()) append(RESET)
                if (url != null) append("\u001b]8;;\u001b\\")
            }
        }
    }
}

/** For a link that the terminal can open. Null for what it should not. */
private fun safeUrl(url: String): String? {
    if (listOf("https://", "http://", "file:///", "mailto:").none { url.startsWith(it, ignoreCase = true) }) return null
    return url.encodeToByteArray().joinToString("") { if (it in 0x21..0x7e) it.toInt().toChar().toString() else "%" + it.toHexString(HexFormat.UpperCase) }
}

const val RESET = "\u001b[0m"
const val BOLD = "\u001b[1m"
const val DIM = "\u001b[2m"
const val ITALIC = "\u001b[3m"
const val UNDERLINE = "\u001b[4m"
const val STRIKE = "\u001b[9m"
const val RED = "\u001b[31m"
const val GREEN = "\u001b[32m"
const val YELLOW = "\u001b[33m"
const val CYAN = "\u001b[36m"

/** Calls [action] with the start and end of each code point, and how many columns it takes. */
inline fun String.forEachCharacter(action: (start: Int, end: Int, columns: Int) -> Unit) {
    var i = 0
    while (i < length) {
        val pair = this[i].isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate()
        val end = if (pair) i + 2 else i + 1
        action(i, end, columnsOf(if (pair) Char.toCodePoint(this[i], this[i + 1]) else this[i].code))
        i = end
    }
}

fun Char.Companion.toCodePoint(high: Char, low: Char) = ((high.code - 0xd800) shl 10) + (low.code - 0xdc00) + 0x10000

fun String.columns(): Int {
    var sum = 0
    forEachCharacter { _, _, columns -> sum += columns }
    return sum
}

/** As terminals count: 0 for what combines with the character before it, 2 for East Asian characters and emoji. */
fun columnsOf(code: Int): Int = when {
    code < 0x300 -> 1
    code in 0x300..0x36f || code in 0x200b..0x200d || code in 0xfe00..0xfe0f || code in 0x20d0..0x20ff || code in 0x1ab0..0x1aff -> 0
    code < 0x1100 -> 1
    code <= 0x115f || code in 0x2e80..0x303e || code in 0x3041..0xa4cf || code in 0xac00..0xd7a3 || code in 0xf900..0xfaff ||
        code in 0xfe30..0xfe6f || code in 0xff00..0xff60 || code in 0xffe0..0xffe6 || code in 0x1f300..0x1f64f || code in 0x1f680..0x1f6ff ||
        code in 0x1f900..0x1faff || code in 0x20000..0x3fffd || code == 0x2705 || code == 0x274c || code == 0x2728 -> 2
    else -> 1
}

/**
 * Lays out clean text between words, after [first] on the first row and [rest], as wide, on the others.
 * [marks] are positions in the text.
 */
fun wrap(
    text: String, width: Int, first: String = "", rest: String = first, style: String = "", marks: List<Row.Mark> = emptyList(), words: Boolean = true,
): List<Row> {
    val room = maxOf(2, width - first.columns())
    val rows = ArrayList<Row>()
    var lineStart = 0
    for (line in text.split("\n")) {
        var start = 0 // of the row
        var used = 0
        var space = -1 // the last place to break at
        fun row(until: Int) {
            var end = until
            if (words) while (end > start && line[end - 1] == ' ') end--
            val prefix = if (rows.isEmpty()) first else rest
            val shift = prefix.length - lineStart - start
            val inside = marks.mapNotNull { mark ->
                val from = maxOf(mark.start, lineStart + start)
                val to = minOf(mark.end, lineStart + end)
                if (from < to) mark.copy(start = from + shift, end = to + shift) else null
            }
            rows += Row(prefix + line.substring(start, end), style, inside)
        }
        line.forEachCharacter { from, _, columns ->
            if (used + columns > room && (line[from] != ' ' || !words)) {
                val end = if (space > start) space else from
                row(end)
                start = if (space > start) space + 1 else from
                space = -1
                used = line.substring(start, from).columns()
            }
            if (words && line[from] == ' ' && line.substring(start, from).isNotBlank()) space = from // not in an indentation
            used += columns
        }
        row(line.length)
        lineStart += line.length + 1
    }
    return rows
}

/** As much of a clean text as fits on one row. */
fun shorten(text: String, width: Int): String {
    val line = text.substringBefore("\n")
    if (line.length == text.length && line.columns() <= width) return line
    var used = 0
    line.forEachCharacter { start, _, columns ->
        if (used + columns > width - 1) return line.substring(0, start) + "…"
        used += columns
    }
    return "$line…"
}
