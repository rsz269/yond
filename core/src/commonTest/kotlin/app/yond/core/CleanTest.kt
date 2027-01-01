package app.yond.core

import kotlin.test.Test
import kotlin.test.assertEquals

class CleanTest {
    @Test fun cleaning() {
        assertEquals("plain é 日本\nx", clean("plain é 日本\nx"))
        assertEquals("red text", clean("\u001b[1;31mred\u001b[0m text"))
        assertEquals("ab", clean("a\u001b]0;title\u0007b"))
        assertEquals("a]52;c;xb", clean("a\u001b]52;c;x\u0000b")) // not terminated: at least harmless
        assertEquals("one\ntwo    x", clean("one\r\ntwo\tx\u0008\u009b"))
        assertEquals("rm txt.exe", clean("rm \u202etxt.exe\u202c"))
    }
}
