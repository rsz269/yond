package app.yond

import app.yond.core.Conversation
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
        assertEquals(Change(5, 0, 1), transcript.update(listOf("next")))
        call("a", "completed")
        assertEquals(Change(4, 1, 1), transcript.update(listOf("next")))
        say("next", "user_message")
        assertEquals(Change(5, 1, 1), transcript.update(emptyList()))
        assertEquals(Row.User("next", sending = false), transcript.rows.last())
    }

    @Test fun callsOpenAndClose() {
        call("a", "completed", output(10))
        say("after")
        transcript.update(listOf("x"))
        fun lines() = (transcript.rows[0] as Row.Call).let { row -> row.lines.map { it.text } to row.hidden }
        assertEquals(emptyList<String>() to 0, lines())
        assertEquals(true, (transcript.rows[0] as Row.Call).details)
        assertEquals(Change(0, 1, 1), transcript.toggle(0))
        assertEquals((1..10).map { "$it" } to 0, lines())
        transcript.toggle(0)
        assertEquals(emptyList<String>(), lines().first)
        assertEquals(3, transcript.rows.size)
    }

    @Test fun editsAndFailures() {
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
                if (random.nextInt(3) == 0) follow(transcript.update(if (random.nextBoolean()) listOf("waiting") else emptyList()))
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
