package app.yond.core

/**
 * Text from outside, made harmless to show: without control characters, which could command a terminal, and
 * without those that make text look like something else by changing its direction. Tabs become spaces.
 */
fun clean(text: String): String {
    if (text.none { it != '\n' && isHarmful(it) }) return text
    // Colors and the like go as a whole, not only their first character.
    return text.replace(SEQUENCE, "").replace("\t", "    ").filter { it == '\n' || !isHarmful(it) }
}

private val SEQUENCE = Regex("\u001b\\[[0-?]*[ -/]*[@-~]|\u001b\\][^\u0007\u001b]*(\u0007|\u001b\\\\)")

private fun isHarmful(char: Char) =
    char < ' ' || char in '\u007f'..'\u009f' || char in '\u202a'..'\u202e' || char in '\u2066'..'\u2069' || char == '\u200e' || char == '\u200f'
