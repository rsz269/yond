package app.yond.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PairingLinkTest {
    private val fp = "ab".repeat(32)

    @Test fun parses() {
        assertEquals(PairingLink("192.168.1.5", 7458, fp, "a-b_C"), PairingLink.parse(" yond://pair?host=192.168.1.5:7458&code=a-b_C&fp=$fp\n"))
        assertEquals("box.local", PairingLink.parse("yond://pair?fp=$fp&code=a&host=box.local%3A1")?.host)
        assertEquals("fe80::1", PairingLink.parse("yond://pair?host=%5Bfe80::1%5D:7458&code=a&fp=$fp")?.host)
    }

    @Test fun rejectsOtherText() {
        for (text in listOf(
            "", "hello", "https://box/pair?code=a", "yond://pair?", "yond://pair?host=box:1&code=a", "yond://pair?host=box:1&fp=$fp",
            "yond://pair?host=box:1&code=&fp=$fp", "yond://pair?host=&code=a&fp=$fp", "yond://pair?host=box&code=a&fp=$fp",
            "yond://pair?host=box:0&code=a&fp=$fp", "yond://pair?host=box:65536&code=a&fp=$fp", "yond://pair?host=box:1&code=a&fp=abc",
            "yond://pair?host=u:p@box:1&code=a&fp=$fp", "yond://pair?host=box:1/x&code=a&fp=$fp", "yond://pair?host=box:1%&code=a&fp=$fp",
            "yond://pair?host=box:1%0d%0a&code=a&fp=$fp", "yond://pair?host=box:1&code=a%0d%0ab&fp=$fp",
        )) assertNull(PairingLink.parse(text), text)
    }
}
