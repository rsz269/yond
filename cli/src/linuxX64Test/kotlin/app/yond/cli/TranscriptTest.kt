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

    @Test fun messagesArePrintedBlockByBlock() {
        running(true)
        say("go", "user_message")
        say("\\n\\nfirst")
        assertEquals(listOf("> go"), finished())
        assertEquals(listOf("", "first"), unfinished())
        say(" line\\nsecond\\n\\n") // could still go on, as far as anyone knows
        assertEquals(emptyList(), finished())
        assertEquals(listOf("", "first line", "second"), unfinished())
        say("third\\n")
        assertEquals(listOf("", "first line", "second"), finished())
        assertEquals(listOf("", "third"), unfinished())
        running(false)
        assertEquals(listOf("", "third"), finished())
        assertEquals(emptyList(), finished() + unfinished())
    }

    /** However the text arrives, what is printed on the way is what would be printed at the end. */
    @Test fun arrivingInPieces() {
        fun rows(pieces: List<String>, width: Int): List<String> {
            val conversation = Conversation()
            val transcript = Transcript(conversation)
            var seq = 0L
            val rows = ArrayList<String>()
            conversation.apply(Update.Changed(Session("s", "/p", null, "", 999, true, 0)))
            for (piece in pieces) {
                val content = kotlinx.serialization.json.JsonPrimitive(piece)
                val event = """{"sessionUpdate":"agent_message_chunk","messageId":"1","content":{"type":"text","text":$content}}"""
                conversation.apply(Update.Event(++seq, Json.parseToJsonElement(event).jsonObject))
                rows += transcript.finished(width).map { it.render() }
            }
            conversation.apply(Update.Changed(Session("s", "/p", null, "", seq, false, 0)))
            return rows + transcript.finished(width).map { it.render() }
        }
        for (width in listOf(20, 60)) {
            val whole = rows(listOf(MARKDOWN), width)
            assertEquals(whole, rows(MARKDOWN.chunked(1), width))
            for (cut in 1 until MARKDOWN.length) assertEquals(whole, rows(listOf(MARKDOWN.take(cut), MARKDOWN.drop(cut)), width), "cut at $cut")
        }
    }

    @Test fun codeIsPrintedAsItArrives() {
        running(true)
        say("```sh\\nls\\ncd")
        assertEquals(listOf("  ls"), finished())
        assertEquals(listOf("  cd"), unfinished())
    }

    @Test fun editsNameTheirFileFromTheFolder() {
        running(true)
        call("a", "completed", ""","kind":"edit","content":[{"type":"diff","path":"/p/src/a.kt","oldText":"1\n","newText":"2\n"}]""")
        call("b", "completed", ""","kind":"edit","content":[{"type":"diff","path":"/q/new","newText":"2\n"}]""")
        assertEquals(listOf("● Edit src/a.kt +1 -1", "  1 - 1", "  1 + 2", "● Write /q/new +1", "  1 + 2"), finished())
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
        assertEquals(listOf("● run b +1 -1", "  1   1", "  2 - 2", "  2 + 3"), finished())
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
        assertEquals("● aaaaaaaa", listing(listOf(sessions[0].copy(running = false, terminal = true)), false, "/", now).take(10))
        assertEquals("5 more: yond list --all", listing(List(25) { sessions[0] }, false, "/", now).trim().lines().last())
        assertEquals(sessions[0], find(sessions, "a"))
        for (wrong in listOf("b", "c")) assertEquals(true, runCatching { find(sessions, wrong) }.exceptionOrNull() is Problem)
    }
}

private val MARKDOWN = """
# Title

Some *text* with `code`,
that **goes on** | here
and a [link](https://example.com/a_b).

- one
- two
  - nested
    more

  second paragraph
- [x] done
  ```kotlin
  fun f() {

      g()
  }
  ```
Not in the list.

1. first
2. second

   ```
   x
   ```

> quoted **text**
> - list

| a | b |
|---|--:|
| 1 | 2 |
| `x` | long cell text |

    indented

    code

***
~~~
open

  fence
""".trimStart()
