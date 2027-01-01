package app.yond.cli

import app.yond.cli.Key.Special.*
import kotlin.test.Test
import kotlin.test.assertEquals

class KeysTest {
    private val decoder = KeyDecoder()
    private fun keys(text: String) = decoder.decode(text.encodeToByteArray())

    @Test fun keys() {
        assertEquals(listOf(Key.Text("héy 😀"), ENTER, Key.Text("x"), INTERRUPT), keys("héy 😀\rx\u0003"))
        assertEquals(listOf<Key>(UP, HOME, HOME, DELETE, WORD_LEFT, WORD_RIGHT, NEW_LINE), keys("\u001b[A\u001bOH\u001b[1~\u001b[3~\u001b[1;5D\u001bf\u001b\r"))
        assertEquals(listOf<Key>(Key.Text("a")), keys("\u001b[99;1u\u001bxa")) // unknown ones
    }

    @Test fun pieces() {
        val bytes = "é\u001b[A\u001b[200~a\rb\u001b[201~z".encodeToByteArray()
        assertEquals(listOf(Key.Text("é"), UP, Key.Paste("a\nb"), Key.Text("z")), bytes.flatMap { decoder.decode(byteArrayOf(it)) })
        assertEquals(false, decoder.unfinished)
    }

    @Test fun escape() {
        assertEquals(emptyList(), keys("\u001b"))
        assertEquals(true, decoder.unfinished)
        assertEquals(listOf<Key>(ESCAPE), decoder.flush())
        assertEquals(listOf<Key>(Key.Text("[A")), keys("[A"))
    }

    @Test fun pastesAreHarmless() {
        assertEquals(listOf<Key>(Key.Paste("1\nls")), keys("\u001b[200~1\r\nls\u001b[31m\u0003\u001b[201~"))
    }
}
