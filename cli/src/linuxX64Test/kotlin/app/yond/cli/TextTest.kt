package app.yond.cli

import kotlin.test.Test
import kotlin.test.assertEquals

class TextTest {
    private fun rows(text: String, width: Int, first: String = "", rest: String = first) = wrap(text, width, first, rest).map { it.text }

    @Test fun cleaning() {
        assertEquals("plain é 日本\nx", clean("plain é 日本\nx"))
        assertEquals("red text", clean("\u001b[1;31mred\u001b[0m text"))
        assertEquals("ab", clean("a\u001b]0;title\u0007b"))
        assertEquals("a]52;c;xb", clean("a\u001b]52;c;x\u0000b")) // not terminated: at least harmless
        assertEquals("one\ntwo    x", clean("one\r\ntwo\tx\u0008\u009b"))
        assertEquals("rm txt.exe", clean("rm \u202etxt.exe\u202c"))
    }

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

    @Test fun shortening() {
        assertEquals("abc", shorten("abc", 3))
        assertEquals("ab…", shorten("abcd", 3))
        assertEquals("日…", shorten("日本語", 4))
        assertEquals("one…", shorten("one\ntwo", 10))
    }
}
