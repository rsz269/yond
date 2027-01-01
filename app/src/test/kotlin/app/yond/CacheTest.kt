package app.yond

import app.yond.core.Session
import app.yond.core.Update
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CacheTest {
    @get:Rule val temporary = TemporaryFolder()
    private val folder by lazy { File(temporary.root, "server") }
    private val cache by lazy { Cache(folder) }

    private fun event(seq: Long, text: String = "é\n\"$seq\"") =
        Update.Event(seq, Json.parseToJsonElement("""{"text":${Json.encodeToString(kotlinx.serialization.serializer<String>(), text)}}""").jsonObject)
    private fun read(id: String) = ArrayList<Long>().also { list -> cache.history(id).read { list += it.seq } }

    @Test fun sessions() {
        assertEquals(emptyList<Session>(), cache.sessions())
        val sessions = listOf(Session("a", "/p", "T", "2026", 3, true, 1), Session("b", "/q", null, "2025", 0, false, 0))
        cache.saveSessions(sessions)
        cache.saveSessions(sessions)
        assertEquals(sessions, Cache(folder).sessions())
        File(folder, "sessions.json").writeText("[{")
        assertEquals(emptyList<Session>(), cache.sessions())
    }

    @Test fun eventsAreAdded() {
        cache.history("s").run {
            add(listOf(event(1), event(2)))
            add(emptyList())
            add(listOf(event(3)))
            close()
        }
        val history = cache.history("s")
        val found = ArrayList<Update.Event>()
        history.read(found::add)
        assertEquals(listOf(1L, 2L, 3L), found.map { it.seq })
        assertEquals(event(2).data, found[1].data)
        history.add(listOf(event(4)))
        history.close()
        assertEquals(listOf(1L, 2L, 3L, 4L), read("s"))
        assertEquals(emptyList<Long>(), read("other"))
    }

    @Test fun theEndIsReadAlone() {
        fun event(seq: Long, kind: String) = Update.Event(seq, Json.parseToJsonElement("""{"sessionUpdate":"$kind","text":"é\"sessionUpdate\":\"plan\" ${"x".repeat(60)}"}""").jsonObject)
        val kinds = listOf("usage_update", "user_message_chunk", "user_message_chunk", "agent_message_chunk", "tool_call", "tool_call_update", "agent_message_chunk", "usage_update")
        cache.history("s").run { add((1L..80L).map { event(it, kinds[((it - 1) % 8).toInt()]) }); close() }
        val file = File(folder, "s.jsonl")
        val length = file.length()
        for (size in 1..length + 10) {
            val end = cache.history("s").readEnd(size)
            val first = end.events.first().seq
            assertEquals((first..80L).toList(), end.events.map { it.seq })
            assertEquals(first == 1L, end.isAll)
            if (end.isAll) assertEquals(emptyList<Update.Event>(), end.before) else {
                assertTrue("$size: $first", ((first - 1) % 8).toInt() in listOf(1, 4))
                assertEquals(1, end.before.size) // how full the context was. No plan: that was only talk of one
                assertTrue(end.before[0].seq < first && end.before[0].seq > first - 16)
            }
        }
        assertEquals(length, file.length())
        file.appendText("{\"seq\":81,")
        assertEquals(80L, cache.history("s").readEnd(1000).events.last().seq)
        assertEquals(length, file.length())
        val lines = file.readLines().toMutableList().also { it[70] = "nonsense" }
        file.writeText(lines.joinToString("") { it + "\n" })
        assertEquals((1L..70L).toList(), cache.history("s").readEnd(3000).events.map { it.seq })
        assertEquals((1L..70L).toList(), read("s"))
    }

    @Test fun aCutOffLineIsDropped() {
        cache.history("s").run { add(listOf(event(1), event(2))); close() }
        val file = File(folder, "s.jsonl")
        val whole = file.readBytes()
        for (length in whole.indices) {
            file.writeBytes(whole.copyOf(length))
            val there = read("s")
            cache.history("s").run { add((there.size + 1L..3L).map(::event)); close() }
            assertEquals("cut at $length", listOf(1L, 2L, 3L), read("s"))
        }
    }

    @Test fun clearingAndDeleting() {
        cache.history("s").run { add(listOf(event(1))); clear(); add(listOf(event(1), event(2))); close() }
        assertEquals(listOf(1L, 2L), read("s"))
        cache.delete("s")
        assertEquals(emptyList<Long>(), read("s"))
        cache.deleteAll()
        assertFalse(folder.exists())
    }

    @Test fun idsStayInTheirFolder() {
        for (id in listOf("../../x", "a/b", "", ".", "x".repeat(500))) {
            cache.history(id).run { add(listOf(event(1))); close() }
            assertEquals(listOf(1L), read(id))
        }
        assertEquals(5, folder.list()!!.size)
        assertEquals(listOf("server"), temporary.root.list()!!.toList())
        assertTrue(folder.list()!!.all { it.endsWith(".jsonl") })
    }
}
