package app.yond.cli

import app.yond.core.Markdown
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RenderTest {
    private fun rows(text: String, width: Int = 40) = Markdown.parse(text).flatMap { render(it, width) }.map { it.text }

    @Test fun places() {
        assertEquals(listOf("• a b c d e", "  f", "  • g"), rows("- a b c d e f\n  - g", 12))
        assertEquals(listOf("│ q", "│ 1. x"), rows("> q\n> 1. x"))
        assertEquals(listOf("•", "    ls"), rows("- ```\n  ls\n  ```").map { it.trimEnd() })
    }

    @Test fun tables() {
        val table = "| name | n |\n|---|--:|\n| **a** | 10 |\n| bcd | 5 |"
        assertEquals(listOf("name   n", "────  ──", "a     10", "bcd    5"), rows(table))
        assertEquals(listOf("name:", "a", "n: 10", "", "name:", "bcd", "n: 5"), rows(table, 6))
    }

    @Test fun nothingIsTooWide() {
        val text = "# A long heading 日本語\n\n> > - a [link](http://x) in a list\n>     1. deeper\n\n|a|b|\n|-|-|\n|some text|more text|\n\n```\nlong code line 日本語\n```\n---"
        for (width in 12..60) for (row in rows(text, width)) assertTrue(row.columns() <= width, "$width: $row")
    }
}
