package app.yond.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairingLinkTest {
    private fun check(text: String, server: String, code: String) {
        val link = PairingLink.parse(text)
        assertEquals(server, link?.server.toString())
        assertEquals(code, link?.code)
    }

    @Test fun pairingUrl() = check(" http://192.168.1.5:3773/pair#token=ABC123\n", "http://192.168.1.5:3773/", "ABC123")

    @Test fun tokenInQuery() = check("https://box.example/pair?token=ABC", "https://box.example/", "ABC")

    @Test fun appLink() =
        check("t3code://pair?pairingUrl=http%3A%2F%2F192.168.1.5%3A3773%2Fpair%23token%3DABC", "http://192.168.1.5:3773/", "ABC")

    @Test fun hostedLink() = check("https://app.example/pair?host=box.example%3A8443#token=ABC", "https://box.example:8443/", "ABC")

    @Test fun rejectsOtherText() {
        for (text in listOf("", "hello", "http://192.168.1.5:3773/pair", "http://h/pair#token=", "t3code://pair", "t3code://other?pairingUrl=http://h/%23token=A", "ftp://h/#token=A")) {
            assertNull(text, PairingLink.parse(text))
        }
    }
}
