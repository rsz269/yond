package app.yond

import app.yond.core.Session
import app.yond.ui.isOld
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

class OlderTest {
    private val now = Instant.parse("2026-01-10T12:00:00Z")
    private val old = Session("s", "/p", null, "2026-01-08T11:59:59Z", 1, running = false, pendingPermissions = 0)

    @Test fun whatIsOld() {
        assertEquals(true, old.isOld(now))
        for (other in listOf(
            old.copy(updatedAt = "2026-01-08T12:00:01Z"), old.copy(updatedAt = "2026-01-08T12:30:00+01:00").copy(running = true),
            old.copy(running = true), old.copy(pendingPermissions = 1), old.copy(terminal = true), old.copy(updatedAt = "?"),
        )) assertEquals("$other", false, other.isOld(now))
        assertEquals(true, old.copy(updatedAt = "2026-01-08T12:30:00+01:00").isOld(now))
    }
}
