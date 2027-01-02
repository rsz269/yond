package app.yond

import app.yond.core.Conversation
import app.yond.core.Picture
import app.yond.core.Session
import app.yond.core.Update
import kotlin.random.Random
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TranscriptTest {
    private val conversation = Conversation("/p")
    private val transcript = Transcript(conversation)
    private var seq = 0L

    private fun add(json: String) = conversation.apply(Update.Event(++seq, Json.parseToJsonElement(json).jsonObject))
    private fun say(text: String, kind: String = "agent_message") =
        add("""{"sessionUpdate":"${kind}_chunk","messageId":"1","content":{"type":"text","text":"$text"}}""")
    private fun call(id: String, status: String, more: String = "") =
        add("""{"sessionUpdate":"tool_call","toolCallId":"$id","title":"run $id","status":"$status"$more}""")
    private fun running(running: Boolean) = conversation.apply(Update.Changed(Session("s", "/p", null, "", seq, running, 0)))
    private fun output(lines: Int) = (1..lines).joinToString("\\n").let { ""","content":[{"type":"content","content":{"type":"text","text":"$it"}}]""" }

    @Test fun onlyWhatChangesIsTold() {
        running(true)
        say("go", "user_message")
        say("One.\\n\\nTw")
        assertEquals(Change(0, 0, 3), transcript.update(emptyList()))
        assertNull(transcript.update(emptyList()))
        say("o.")
        assertEquals(Change(2, 1, 1), transcript.update(emptyList()))
        say("\\n\\nThree.")
        assertEquals(Change(3, 0, 1), transcript.update(emptyList()))
        call("a", "in_progress")
        assertEquals(Change(4, 0, 1), transcript.update(listOf()))
        assertEquals(Change(5, 0, 1), transcript.update(listOf(Draft("next"))))
        call("a", "completed")
        assertEquals(Change(4, 1, 1), transcript.update(listOf(Draft("next"))))
        say("next", "user_message")
        assertEquals(Change(5, 1, 1), transcript.update(emptyList()))
        assertEquals(Row.User("next", sending = false, delivery = Delivery.PENDING), transcript.rows.last())
        add("""{"sessionUpdate":"_yond/turn_ended","stopReason":"end_turn","messageId":"1"}""")
        assertEquals(Change(5, 1, 1), transcript.update(emptyList()))
        assertEquals(Row.User("next", sending = false, delivery = Delivery.PROCESSED), transcript.rows.last())
    }

    @Test fun callsOpenAndClose() {
        call("a", "completed", output(10))
        say("after")
        transcript.update(listOf(Draft("x")))
        fun lines() = (transcript.rows[0] as Row.Call).let { row -> row.lines.map { it.text } to row.hidden }
        assertEquals(emptyList<String>() to 0, lines())
        assertEquals(true, (transcript.rows[0] as Row.Call).details)
        assertEquals(Change(0, 1, 1), transcript.toggle(0))
        assertEquals((1..10).map { "$it" } to 0, lines())
        transcript.toggle(0)
        assertEquals(emptyList<String>(), lines().first)
        assertEquals(3, transcript.rows.size)
    }

    @Test fun pictures() {
        val shot = ""","kind":"read","locations":[{"path":"/p/x.png"}]"""
        running(true)
        call("a", "in_progress", shot)
        transcript.update(emptyList())
        assertEquals(1, transcript.rows.size) // it may not be there yet
        call("a", "completed", shot)
        say("See [it](y.png), [it](y.png).\\n\\nAnd [that](y.png) and [z](z.png).")
        say("[no](n.png)", "agent_thought")
        add("""{"sessionUpdate":"user_message_chunk","messageId":"2","content":{"type":"image","_meta":{"blob":"b"}}}""")
        val sent = Picture(blob = "c")
        transcript.update(listOf(Draft("", listOf(sent))))
        fun file(path: String, occasion: String) = Row.Pictures(listOf(Picture(path = path, occasion = occasion)))
        val rows = transcript.rows
        assertEquals(listOf(1, 3, 5, 7, 8), rows.indices.filter { rows[it] is Row.Pictures })
        assertEquals(listOf(file("/p/x.png", "a"), file("y.png", "1"), file("z.png", "1")), listOf(rows[1], rows[3], rows[5]))
        assertEquals(Row.Pictures(listOf(Picture(blob = "b")), mine = true, delivery = Delivery.PENDING), rows[7])
        assertEquals(Row.Pictures(listOf(sent), mine = true, sending = true, delivery = Delivery.SENDING), rows[8])
    }

    @Test fun editsAndFailures() {
        conversation.apply(Update.Changed(Session("s", "/p", null, "", seq, false, 0, coalesce = false)))
        call("a", "completed", ""","kind":"edit","content":[{"type":"diff","path":"/p/a.kt","oldText":"1\n2\n","newText":"1\n3\n"}]""")
        call("b", "completed", ""","rawOutput":{"exit_code":2}""")
        transcript.update(emptyList())
        transcript.toggle(0)
        val (edit, failure) = transcript.rows.map { it as Row.Call }
        assertEquals("Edit a.kt" to "+1 -1", edit.title to edit.result)
        assertEquals(listOf("1   1", "2 - 2", "2 + 3"), edit.lines.map { it.text })
        assertEquals(Triple("run b", "exit code 2", Row.Call.State.FAILED), Triple(failure.title, failure.result, failure.state))
        assertEquals(true to false, edit.details to failure.details)
    }

    @Test fun coalescesConsecutiveCallsWithTwoLevelExpand() {
        transcript.showThoughts(false)
        call("e1", "completed", ""","kind":"edit","content":[{"type":"diff","path":"/p/a.kt","oldText":"1\n2\n","newText":"1\n3\n"}]""")
        say("thinking between calls", "agent_thought")
        call("e2", "completed", ""","kind":"edit","content":[{"type":"diff","path":"/p/b.kt","oldText":"x\n","newText":"y\n"}]""")
        call("r1", "completed", ""","kind":"read","title":"File /p/c.kt"""")
        call("x1", "completed", ""","kind":"execute","rawInput":{"CommandLine":"pytest"}""")
        transcript.update(emptyList())

        // Level 0: single collapsed summary row.
        assertEquals(1, transcript.rows.size)
        val group = transcript.rows[0] as Row.CallGroup
        assertEquals("2 file edits, 1 file read and 1 tool execution", group.title)
        assertEquals("+2 -2", group.result)
        assertEquals(false, group.expanded)

        // Level 1: expand group -> header + 4 nested calls.
        transcript.toggleGroup(group.firstItem)
        assertEquals(5, transcript.rows.size)
        assertEquals(true, (transcript.rows[0] as Row.CallGroup).expanded)
        val nestedEdit = transcript.rows[1] as Row.Call
        assertEquals(true, nestedEdit.nested)
        assertEquals("Edit a.kt", nestedEdit.title)
        assertEquals(emptyList<Line>(), nestedEdit.lines)

        // Level 2: expand individual call inside the group.
        transcript.toggle(nestedEdit.item)
        assertEquals(listOf("1   1", "2 - 2", "2 + 3"), (transcript.rows[1] as Row.Call).lines.map { it.text })

        // Turning off coalesce for this conversation shows individual calls directly.
        conversation.apply(Update.Changed(Session("s", "/p", null, "", seq, false, 0, coalesce = false)))
        transcript.update(emptyList())
        assertEquals(4, transcript.rows.size)
        assertEquals(false, (transcript.rows[0] as Row.Call).nested)
    }

    @Test fun whatMayNotFitInTheTitleIsInTheDetails() {
        call("a", "completed", ""","kind":"execute","rawInput":{"CommandLine":"cd x &&\n make"}""")
        transcript.update(emptyList())
        assertEquals(true, (transcript.rows[0] as Row.Call).details)
        transcript.toggle(0)
        assertEquals(listOf("cd x &&", " make"), (transcript.rows[0] as Row.Call).lines.map { it.text })
    }

    @Test fun longCodeIsInPieces() {
        say("```\\n" + "some code\\n".repeat(1000) + "```")
        transcript.update(emptyList())
        assertEquals(17, transcript.rows.size)
    }

    /** Whoever follows the changes has the same rows as somebody who comes at the end. */
    @Test fun changesAddUp() {
        val random = Random(1)
        repeat(300) {
            val conversation = Conversation("/p")
            val transcript = Transcript(conversation)
            val seen = ArrayList<Row>()
            fun follow(change: Change?) {
                if (change == null) return assertEquals(seen, transcript.rows)
                seen.subList(change.start, change.start + change.removed).clear()
                seen.addAll(change.start, transcript.rows.subList(change.start, change.start + change.inserted))
                assertEquals(seen, transcript.rows)
            }
            var seq = 0L
            repeat(40) {
                val id = random.nextInt(4)
                val event = when (random.nextInt(8)) {
                    0 -> """{"sessionUpdate":"user_message_chunk","messageId":"u$seq","content":{"type":"text","text":"hi"}}"""
                    1, 2, 3 -> """{"sessionUpdate":"agent_message_chunk","messageId":"m$id","content":{"type":"text","text":"${listOf("a ", "\\n\\n", "- x\\n", "```\\n")[random.nextInt(4)]}"}}"""
                    4 -> """{"sessionUpdate":"tool_call","toolCallId":"$id","title":"t","status":"${listOf("pending", "in_progress", "completed", "failed")[random.nextInt(4)]}"}"""
                    5 -> """{"sessionUpdate":"_yond/permission_requested","requestId":"$id","toolCall":{"title":"rm"},"options":[{"optionId":"y","name":"Yes","kind":"allow_once"}]}"""
                    6 -> """{"sessionUpdate":"_yond/permission_resolved","requestId":"$id","outcome":{"optionId":"y"}}"""
                    else -> null
                }
                if (event != null) conversation.apply(Update.Event(++seq, Json.parseToJsonElement(event).jsonObject))
                else conversation.apply(Update.Changed(Session("s", "/p", null, "", seq, random.nextBoolean(), 0)))
                if (random.nextInt(3) == 0) follow(transcript.update(if (random.nextBoolean()) listOf(Draft("waiting")) else emptyList()))
                if (random.nextInt(5) == 0 && conversation.items.isNotEmpty()) {
                    follow(transcript.update(emptyList()))
                    follow(transcript.toggle(random.nextInt(conversation.items.size)))
                }
            }
            follow(transcript.update(emptyList()))
            val opened = transcript.rows.map { if (it is Row.Call) it.copy(lines = emptyList()) else it }
            val fresh = Transcript(conversation).also { conversation.apply(Update.Changed(Session("s", "/other", null, "", seq, conversation.running, 9))) }
            fresh.update(emptyList())
            assertEquals(fresh.rows, opened)
        }
    }
}
