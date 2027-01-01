package app.yond.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class MarkdownTest {
    private val letters = mapOf(Style.BOLD to "b", Style.ITALIC to "i", Style.CODE to "c", Style.STRIKE to "s", Style.LINK to "a")

    private fun show(text: Styled): String = buildString {
        for (i in 0..text.text.length) {
            text.spans.filter { it.end == i }.reversed().forEach { append("</${letters[it.style]}>") }
            text.spans.filter { it.start == i }.forEach { append("<${letters[it.style]}${it.url?.let { " $it" }.orEmpty()}>") }
            if (i < text.text.length) append(text.text[i])
        }
    }

    private fun show(block: Block): String {
        val place = ">".repeat(block.place.quotes) + " ".repeat(block.place.indent) + block.place.marker.orEmpty()
        return "$place|" + when (block) {
            is Block.Paragraph -> show(block.text)
            is Block.Heading -> "h${block.level} ${show(block.text)}"
            is Block.Code -> "code ${block.language}: ${block.code}"
            is Block.Table -> block.rows.joinToString(" / ") { row -> row.joinToString(" ; ") { show(it) } } + " " + block.alignments.joinToString("") { it.name.take(1) }
            is Block.Rule -> "rule"
        }
    }

    private fun inline(text: String) = show(Markdown.parse(text).single()).removePrefix("|")
    private fun check(text: String, vararg blocks: String) = assertEquals(blocks.toList(), Markdown.parse(text).map(::show))

    @Test fun emphasis() {
        for ((text, expected) in listOf(
            "*a* **b** ***c*** ~~d~~ _e_ __f__" to "<i>a</i> <b>b</b> <i><b>c</b></i> <s>d</s> <i>e</i> <b>f</b>",
            "**a *b* c**" to "<b>a <i>b</i> c</b>",
            "snake_case_name and 2 * 3 * 4" to "snake_case_name and 2 * 3 * 4",
            "**not closed" to "**not closed",
            "\\*plain\\* a\\b" to "*plain* a\\b",
            "*.kt and *.java" to "*.kt and *.java",
            "**`a*b`**: c" to "<b><c>a*b</c></b>: c",
            "~/a and ~/b" to "~/a and ~/b",
            "a &lt;b&gt; &amp; &x;" to "a <b> & &x;",
        )) assertEquals(expected, inline(text), text)
    }

    @Test fun code() {
        for ((text, expected) in listOf(
            "`a` ``b`c`` `` ` ``" to "<c>a</c> <c>b`c</c> <c>`</c>",
            "`open" to "`open",
            "`**a**`" to "<c>**a**</c>",
        )) assertEquals(expected, inline(text), text)
    }

    @Test fun links() {
        for ((text, expected) in listOf(
            "[a **b**](http://x/y_z(1) \"title\")!" to "<a http://x/y_z(1)>a <b>b</b></a>!",
            "see https://a.b/c_d_e. And (http://x/y)." to "see <a https://a.b/c_d_e>https://a.b/c_d_e</a>. And (<a http://x/y>http://x/y</a>).",
            "<https://a.b>" to "<a https://a.b>https://a.b</a>",
            "![pic](a.png)" to "<a a.png>pic</a>",
            "[](http://x/)" to "<a http://x/>http://x/</a>",
            "a[0](1) [x] [y][z]" to "a<a 1>0</a> [x] [y][z]",
            "[`f.kt`](file:///p/f.kt)" to "<a file:///p/f.kt><c>f.kt</c></a>",
        )) assertEquals(expected, inline(text), text)
    }

    @Test fun linksThatPretend() {
        assertEquals("<a https://evil.com/>https://bank.com</a> (https://evil.com/)", inline("[https://bank.com](https://evil.com/)"))
        assertEquals("<a https://evil.com/>bank.com</a> (https://evil.com/)", inline("[bank.com](https://evil.com/)"))
        assertEquals("<a https://bank.com@evil.com/>bank.com</a> (https://bank.com@evil.com/)", inline("[bank.com](https://bank.com@evil.com/)"))
        assertEquals("<a https://www.bank.com/login>bank.com</a>", inline("[bank.com](https://www.bank.com/login)"))
    }

    @Test fun lineBreaks() = assertEquals("a\nb\nc\nd\ne", inline("a\nb  \nc\\\nd<br>e"))

    @Test fun blocks() {
        check("# A #\ntext\nmore\n\n## *B*\n---\nend", "|h1 A", "|text\nmore", "|h2 <i>B</i>", "|rule", "|end")
        check("```kotlin\na\n\n  b\n```\nx", "|code kotlin: a\n\n  b", "|x")
        check("````\n```\n````", "|code : ```")
        check("```\nopen\n", "|code : open")
        check("a\n\n    b\n\n      c\n\nd", "|a", "|code : b\n\n  c", "|d")
        check("#hashtag and\n#5", "|#hashtag and\n#5")
    }

    @Test fun lists() {
        check("- a\n  more\n- b\n\n  second\n* c", "  •|a\nmore", "  •|b", "  |second", "  •|c")
        check("1. a\n   - b\n     - c\n10. d", "   1.|a", "     •|b", "       •|c", "    10.|d")
        check("1. a\n  - b\n2. c", "   1.|a", "     •|b", "   2.|c") // indented too little
        check("- [ ] a\n- [x] b", "  ☐|a", "  ☑|b")
        check("- a:\n  ```\n  x\n  ```\nafter", "  •|a:", "  |code : x", "|after")
        check("1. do:\n```\nx\n```\n2. y", "   1.|do:", "|code : x", "   2.|y")
        check("in\n2024. That year", "|in\n2024. That year")
        check("-\n- b", "  •|", "  •|b")
    }

    @Test fun quotes() {
        check("> a\nlazy\n> - b\n\nc", ">|a\nlazy", ">  •|b", "|c")
        check(">> a", ">>|a")
        assertTrue(Markdown.parse(">".repeat(10_000)).size <= 1)
        assertTrue(Markdown.parse("- ".repeat(10_000) + "a").isNotEmpty())
    }

    @Test fun tables() {
        check("| a | b |\n|:-:|--:|\n| `x\\|y` | 2 | 3 |\n| z |\n\nend", "|a ; b / <c>x|y</c> ; 2 / z ;  CR", "|end")
        check("a | b\nno table", "|a | b\nno table")
        check("text\na|b\n-|-\n1|2", "|text", "|a ; b / 1 ; 2 LL")
    }

    /** Text that would take forever if anything were looked for again and again. */
    @Test fun hostileTextIsQuick() {
        val start = TimeSource.Monotonic.markNow()
        for (piece in listOf("*a ", "a**b", "_a*", "[", "[a](", "`".repeat(3) + "a`", "<", "![", "> ", "- ", "|", "~~a", "https://", "\\", "a*_")) {
            Markdown.parse(piece.repeat(5_000))
            Markdown.parse((piece + "\n").repeat(3_000))
        }
        assertTrue(start.elapsedNow() < 20.seconds, "took ${start.elapsedNow()}")
    }
}
