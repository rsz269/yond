package app.yond.cli

import app.yond.core.Conversation
import app.yond.core.Session
import app.yond.core.Update
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class TranscriptTest {
    private val conversation = Conversation()
    private val transcript = Transcript(conversation)
    private var seq = 0L

    private fun add(json: String) = conversation.apply(Update.Event(++seq, Json.parseToJsonElement(json).jsonObject))
    private fun say(text: String, kind: String = "agent_message") =
        add("""{"sessionUpdate":"${kind}_chunk","messageId":"1","content":{"type":"text","text":"$text"}}""")
    private fun running(running: Boolean) = conversation.apply(Update.Changed(Session("s", "/p", null, "", seq, running, if (running) 1 else 0)))
    private fun call(id: String, status: String, more: String = "") =
        add("""{"sessionUpdate":"tool_call","toolCallId":"$id","title":"run $id","status":"$status"$more}""")
    private fun finished(width: Int = 40) = transcript.finished(width).map { it.text }
    private fun unfinished(width: Int = 40) = transcript.unfinished(width).map { it.text }

    @Test fun messagesArePrintedLineByLine() {
        running(true)
        say("go", "user_message")
        say("\\n\\nfirst")
        assertEquals(listOf("> go"), finished())
        assertEquals(listOf("", "first"), unfinished())
        say(" line\\nsecond\\n")
        assertEquals(listOf("", "first line"), finished())
        assertEquals(listOf("second"), unfinished())
        say("\\nthird")
        assertEquals(listOf("second"), finished().dropLastWhile { it.isEmpty() })
        assertEquals("third", unfinished().last())
        running(false)
        assertEquals("third", finished().last())
        assertEquals(emptyList(), finished() + unfinished())
    }

    @Test fun aWholeConversationAtOnce() {
        say("go", "user_message")
        say("Let me see.\\n\\n", "agent_thought")
        call("a", "completed")
        call("b", "completed")
        say("One.\\n\\nTwo.")
        assertEquals(listOf("> go", "", "  Let me see.", "", "● run a", "● run b", "", "One.", "", "Two."), finished())
    }

    @Test fun toolCallsWaitForEarlierOnes() {
        running(true)
        call("a", "in_progress")
        call("b", "completed")
        assertEquals(emptyList(), finished())
        assertEquals(listOf("○ run a", "● run b"), unfinished())
        call("a", "completed")
        assertEquals(listOf("● run a", "● run b"), finished())
        assertEquals(emptyList(), unfinished())
    }

    @Test fun output() {
        val text = (1..9).joinToString("\\r\\n") { "line $it" }
        call("a", "completed", ""","rawOutput":{"exit_code":3},"content":[{"type":"content","content":{"type":"text","text":"$text"}}]""")
        assertEquals(listOf("● run a (exit code 3)", "  … 4 more lines") + (5..9).map { "  line $it" }, finished())
        call("b", "completed", ""","content":[{"type":"diff","path":"/a","oldText":"1\n2\n","newText":"1\n3\n"}]""")
        assertEquals(listOf("● run b", "  - 2", "  + 3"), finished())
    }

    @Test fun questionsShowEverythingThatMatters() {
        running(true)
        add("""{"sessionUpdate":"_yond/permission_requested","requestId":"r","toolCall":{"title":"Clean up","rawInput":{"CommandLine":"rm -rf build \u001b[8m&& rm -rf /home"}},
            "options":[{"optionId":"y","name":"Allow","kind":"allow_once"},{"optionId":"n","name":"Deny","kind":"reject_once"}]}""")
        assertEquals(emptyList(), finished() + unfinished())
        val question = transcript.question(conversation.waiting!!, 24).map { it.text }
        assertEquals(listOf("? Clean up", "  $ rm -rf build && rm", "    -rf /home", "  1 Allow   2 Deny"), question)
        add("""{"sessionUpdate":"_yond/permission_resolved","requestId":"r","outcome":{"optionId":"n"}}""")
        assertEquals(listOf("✗ Deny: Clean up"), finished())
    }

    @Test fun listings() {
        fun session(id: String, cwd: String, updated: String, running: Boolean = false, asks: Int = 0) = Session(id, cwd, "T", updated, 1, running, asks)
        val now = Instant.parse("2026-01-02T00:00:00Z")
        val sessions = listOf(
            session("aaaaaaaa-1", "/home/u/p", "2026-01-01T23:57:59.123Z", running = true),
            session("bbbbbbbb-1", "/home/user2", "2026-01-01T20:00:00Z", running = true, asks = 1),
            session("bbbbbbbb-2", "/home/u", "bad"),
        )
        assertEquals(
            "▸ aaaaaaaa    2m  ~/p          T\n? bbbbbbbb    4h  /home/user2  T\n  bbbbbbbb     ?  ~            T\n",
            listing(sessions, false, "/home/u", now),
        )
        assertEquals("5 more: yond list --all", listing(List(25) { sessions[0] }, false, "/", now).trim().lines().last())
        assertEquals(sessions[0], find(sessions, "a"))
        for (wrong in listOf("b", "c")) assertEquals(true, runCatching { find(sessions, wrong) }.exceptionOrNull() is Problem)
    }
}
