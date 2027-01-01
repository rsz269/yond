package app.yond.cli

import app.yond.cli.Key.Special.*
import kotlin.test.Test
import kotlin.test.assertEquals

class EditorTest {
    private val editor = Editor()

    private fun after(vararg keys: Any): String {
        for (key in keys) if (key is String) editor.insert(key) else editor.press(key as Key.Special)
        editor.insert("|")
        return editor.text.also { editor.press(BACKSPACE) }
    }

    @Test fun editing() {
        assertEquals("ab|c", after("abc", LEFT))
        assertEquals("a|c", after(BACKSPACE))
        assertEquals("a|", after(DELETE))
        assertEquals("one |three", after(KILL_LINE, "one two three", WORD_LEFT, KILL_WORD))
        assertEquals("one three|", after(WORD_RIGHT))
        assertEquals("|", after(HOME, KILL_REST, BACKSPACE, LEFT, DELETE))
        assertEquals("|", after("e\u0301😀", BACKSPACE, BACKSPACE))
    }

    @Test fun lines() {
        assertEquals("lo|ng\nab\nxyz", after("long\nab\nxyz", LEFT, UP, UP))
        assertEquals("long\nab|\nxyz", after(RIGHT, DOWN))
        assertEquals("long\nab\n|xyz", after(DOWN, HOME))
    }

    @Test fun history() {
        editor.insert("one"); editor.take()
        editor.insert("two"); editor.take()
        assertEquals("one|", after("draft", UP, UP, UP))
        assertEquals("draft|", after(DOWN, DOWN, DOWN))
    }

    private fun Editor.Layout.show() = rows.map { it.text } to (cursorRow to cursorColumn)

    @Test fun layout() {
        assertEquals(listOf("› ") to (0 to 2), editor.layout(10, 5).show())
        editor.insert("abcdefgh\nij")
        assertEquals(listOf("› abcdefg", "  h", "  ij") to (2 to 4), editor.layout(10, 5).show())
        assertEquals(listOf("  h", "  ij") to (1 to 4), editor.layout(10, 2).show())
        repeat(3) { editor.press(LEFT) }
        assertEquals(1 to 3, editor.layout(10, 5).show().second)
        editor.press(LEFT)
        assertEquals(1 to 2, editor.layout(10, 5).show().second)
    }
}
