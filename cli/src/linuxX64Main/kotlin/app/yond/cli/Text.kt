package app.yond.cli

/** One line on the screen: plain text and how all of it looks. */
data class Row(val text: String, val style: String = "") {
    val width get() = text.columns()
    fun render() = if (style.isEmpty()) text else "$style$text$RESET"
}

const val RESET = "\u001b[0m"
const val BOLD = "\u001b[1m"
const val DIM = "\u001b[2m"
const val RED = "\u001b[31m"
const val GREEN = "\u001b[32m"
const val YELLOW = "\u001b[33m"
const val CYAN = "\u001b[36m"

/**
 * Text from outside, made harmless: without control characters, which could command the terminal, and without
 * those that make text look like something else by changing its direction.
 */
fun clean(text: String): String {
    if (text.none { it != '\n' && (it < ' ' || it in '\u007f'..'\u009f' || isDirection(it)) }) return text
    // Colors and the like go as a whole, not only their first character.
    return text.replace(SEQUENCE, "").replace("\t", "    ").filter { it == '\n' || !(it < ' ' || it in '\u007f'..'\u009f' || isDirection(it)) }
}

private val SEQUENCE = Regex("\u001b\\[[0-?]*[ -/]*[@-~]|\u001b\\][^\u0007\u001b]*(\u0007|\u001b\\\\)")
private fun isDirection(char: Char) = char in '\u202a'..'\u202e' || char in '\u2066'..'\u2069' || char == '\u200e' || char == '\u200f'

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

/** Lays out clean text between words, after [first] on the first row and [rest], as wide, on the others. */
fun wrap(text: String, width: Int, first: String = "", rest: String = first, style: String = ""): List<Row> {
    val room = maxOf(2, width - first.columns())
    val rows = ArrayList<Row>()
    for (line in text.split("\n")) {
        var start = 0 // of the row
        var used = 0
        var space = -1 // the last place to break at
        fun row(end: Int) { rows += Row((if (rows.isEmpty()) first else rest) + line.substring(start, end).trimEnd(), style) }
        line.forEachCharacter { from, _, columns ->
            if (used + columns > room && line[from] != ' ') {
                val end = if (space > start) space else from
                row(end)
                start = if (space > start) space + 1 else from
                space = -1
                used = line.substring(start, from).columns()
            }
            if (line[from] == ' ' && line.substring(start, from).isNotBlank()) space = from // not in an indentation
            used += columns
        }
        row(line.length)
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
