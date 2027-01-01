package app.yond.cli

import kotlin.test.Test
import kotlin.test.assertEquals

class TextTest {
    private fun rows(text: String, width: Int, first: String = "", rest: String = first) = wrap(text, width, first, rest).map { it.text }

    @Test fun widths() {
        assertEquals(listOf(3, 4, 1, 2, 1), listOf("abc", "日本", "e\u0301", "😀", "é").map { it.columns() })
    }

    @Test fun wrapping() {
        assertEquals(listOf("the quick", "brown fox"), rows("the quick brown fox", 10))
        assertEquals(listOf("the quick", "brown"), rows("the quick brown", 9))
        assertEquals(listOf("abcdef", "ghij k"), rows("abcdefghij k", 6))
        assertEquals(listOf("> one", "  two", "", "  x").map { it.trimEnd() }, rows("one two\n\nx", 6, "> ", "  ").map { it.trimEnd() })
        assertEquals(listOf("日本", "語"), rows("日本語", 5))
        assertEquals(listOf("    indented", "code"), rows("    indented code", 14))
        assertEquals(listOf(""), rows("", 10))
        for (width in 1..30) for (row in wrap("a 日本語 word, averyveryverylongword 😀😀 x  y", width, "  ")) assertEquals(true, row.width <= maxOf(4, width))
    }

    @Test fun wrappingKeepsMarks() {
        val text = "one two three"
        val rows = wrap(text, 7, "> ", "  ", marks = listOf(Row.Mark(4, 13, BOLD)))
        assertEquals(listOf("two", "three"), rows.flatMap { row -> row.marks.map { row.text.substring(it.start, it.end) } })
    }

    @Test fun links() {
        fun link(url: String) = Row("x", marks = listOf(Row.Mark(0, 1, UNDERLINE, url))).render()
        assertEquals("\u001b]8;;https://a.b/%C3%A9\u001b\\${UNDERLINE}x$RESET\u001b]8;;\u001b\\", link("https://a.b/é"))
        assertEquals("${UNDERLINE}x$RESET", link("javascript:alert(1)"))
        assertEquals(false, '\u0007' in link("https://a/\u0007") || "\u001b]0" in link("https://a/\u001b]0;t"))
    }

    @Test fun shortening() {
        assertEquals("abc", shorten("abc", 3))
        assertEquals("ab…", shorten("abcd", 3))
        assertEquals("日…", shorten("日本語", 4))
        assertEquals("one…", shorten("one\ntwo", 10))
    }
}
