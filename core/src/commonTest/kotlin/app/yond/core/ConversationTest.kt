package app.yond.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/** With events in the form agy 1.6.6 sends them. */
class ConversationTest {
    private val conversation = Conversation()
    private var seq = 0L

    private fun add(json: String) = conversation.apply(Update.Event(++seq, Json.parseToJsonElement(json).jsonObject))
    private fun say(text: String, id: String = "step-1", kind: String = "agent_message") =
        add("""{"sessionUpdate":"${kind}_chunk","messageId":"$id","content":{"type":"text","text":"$text"}}""")
    private fun changed(lastSeq: Long, running: Boolean, permissions: Int = 0) =
        conversation.apply(Update.Changed(Session("s", "/p", "T", "", lastSeq, running, permissions)))
    private fun <T> item(index: Int) = @Suppress("UNCHECKED_CAST") (conversation.items[index] as T)

    @Test fun partsOfAFileAreOneDiff() {
        val conversation = Conversation("/p")
        fun part(path: String, line: Int) = """{"type":"diff","path":"$path","oldText":"a\nb","newText":"a\nc","_meta":{"oldLine":$line,"newLine":${line + 1}}}"""
        val call = """{"sessionUpdate":"tool_call","toolCallId":"1","kind":"edit","content":[${part("/p/a", 10)},${part("/p/a", 50)},${part("/p/b", 1)}]}"""
        conversation.apply(Update.Event(1, Json.parseToJsonElement(call).jsonObject))
        val diffs = (conversation.items.single() as ToolCall).diffs
        assertEquals(listOf("/p/a" to 2, "/p/b" to 1), diffs.map { it.path to it.added })
        assertEquals(listOf(listOf(11, 11, 12), listOf(51, 51, 52)), diffs[0].hunks().map { hunk -> hunk.map { it.number } })
    }

    @Test fun picturesInMessages() {
        fun image(blob: String) = add("""{"sessionUpdate":"user_message_chunk","messageId":"m","content":{"type":"image","mimeType":"image/png","_meta":{"blob":"$blob"}}}""")
        say("look", "m", "user_message")
        image("1")
        image("2")
        val message = item<Message>(0)
        assertEquals(listOf("look", "1", "2"), listOf(message.text) + message.pictures.map { it.blob })
        assertEquals(1, conversation.items.size)
    }

    @Test fun picturesOfTools() {
        fun call(id: String, more: String) = add("""{"sessionUpdate":"tool_call","toolCallId":"$id","status":"completed"$more}""")
        call("a", ""","locations":[{"path":"/p/x.PNG"},{"path":"/p/x.PNG"},{"path":"/p/x.kt"},{"path":"png"}]""")
        assertEquals(listOf(Picture(path = "/p/x.PNG", occasion = "a")), item<ToolCall>(0).pictures)
        call("b", ""","locations":[{"path":"/p/x.png"}],"content":[{"type":"content","content":{"type":"image","_meta":{"blob":"1"}}}]""")
        assertEquals(listOf(Picture(blob = "1")), item<ToolCall>(1).pictures)
        call("b", "") // says nothing new
        assertEquals(1, item<ToolCall>(1).pictures.size)
    }

    @Test fun linkedPictures() {
        say("[a](file:///p/a%20%C4%85.png) ![](b/c.jpg) [a](file:///p/a%20%C4%85.png) | [d](https://x.org/d.png) [e](//x.org/e.png) [f](f.kt) `g.png` [h](50%.png)")
        val message = item<Message>(0)
        assertEquals(listOf("/p/a ą.png", "b/c.jpg", "50%.png"), Picture.linked(message.blocks, message).map { it.path })
        assertEquals("a ą.png", Picture.linked(message.blocks, message)[0].name)
    }

    @Test fun partial() {
        val conversation = Conversation("/p", partial = true)
        fun add(seq: Long, json: String) = conversation.apply(Update.Event(seq, Json.parseToJsonElement(json).jsonObject))
        add(7, """{"sessionUpdate":"tool_call_update","toolCallId":"before","status":"completed"}""")
        add(8, """{"sessionUpdate":"tool_call","toolCallId":"here","title":"x"}""")
        add(9, """{"sessionUpdate":"tool_call_update","toolCallId":"here","status":"completed"}""")
        assertEquals(listOf("x" to ToolCall.Status.DONE), conversation.items.map { (it as ToolCall).title to it.status })
    }

    @Test fun startsOverInTheMiddle() {
        val conversation = Conversation("/p")
        fun add(seq: Long, json: String) = conversation.apply(Update.Event(seq, Json.parseToJsonElement(json).jsonObject))
        add(1, """{"sessionUpdate":"user_message_chunk","messageId":"m","content":{"type":"text","text":"old"}}""")
        conversation.takeChanged()
        add(2, """{"sessionUpdate":"_yond/history_replaced"}""")
        assertEquals(0, conversation.items.size)
        add(3, """{"sessionUpdate":"user_message_chunk","content":{"type":"text","text":"new"}}""")
        assertEquals(listOf("new"), conversation.items.map { (it as Message).text })
        assertEquals(0 to 3L, conversation.takeChanged() to conversation.lastSeq)
    }

    @Test fun messages() {
        say("do it", "m1", "user_message")
        say("hm", kind = "agent_thought")
        say("a")
        say("b")
        add("""{"sessionUpdate":"usage_update","used":1}""")
        say("c")
        say("d", "step-2")
        add("""{"sessionUpdate":"user_message_chunk","messageId":"m2","content":{"type":"audio","data":"x"}}""")
        assertEquals(
            listOf("USER do it", "THOUGHT hm", "AGENT abc", "AGENT d", "USER [audio]"),
            conversation.items.map { it as Message; "${it.role} ${it.text}" },
        )
        assertTrue(conversation.has("m1") && conversation.has("m2"))
        assertFalse(conversation.has("step-1"))
    }

    @Test fun commands() {
        val call = """"toolCallId":"c1","name":"run_command","kind":"execute","title":"ls","rawInput":{"CommandLine":"ls -l"}"""
        changed(9, running = true)
        add("""{"sessionUpdate":"tool_call",$call,"status":"in_progress"}""")
        val tool = item<ToolCall>(0)
        assertEquals(ToolCall.Status.RUNNING, tool.status)
        assertFalse(conversation.isFinal(0))
        add("""{"sessionUpdate":"tool_call_update",$call,"status":"completed","rawOutput":{"exit_code":2},
            "content":[{"type":"content","content":{"type":"text","text":"Command exited with code 2.\n\nCommand output:\nno\r\n"}}]}""")
        assertTrue(conversation.isFinal(0))
        assertEquals(listOf<Any?>("ls", "ls -l", "no\r\n", 2), listOf(tool.title, tool.command, tool.output, tool.exitCode))
        assertEquals(1, conversation.items.size)
        add("""{"sessionUpdate":"tool_call_update","toolCallId":"c1","status":"failed"}""") // only what changed
        assertEquals("ls" to ToolCall.Status.FAILED, tool.title to tool.status)
    }

    @Test fun askQuestionShowsQuestionAndOptions() {
        add(
            """{"sessionUpdate":"tool_call","toolCallId":"q1","title":"Run ask_question","status":"failed",
            "rawInput":{"questions":[
                {"question":"Which target?","options":["(Recommended) Release","Debug"]},
                {"question":"Extras?","is_multi_select":true,"options":["Logs","Metrics"]}
            ]},
            "rawOutput":{"error":"not interactive"}}""",
        )
        val tool = item<ToolCall>(0)
        assertEquals("Which target?", tool.title)
        assertEquals("Which target?\n1. (Recommended) Release\n2. Debug\n\nExtras?\n1. Logs\n2. Metrics", tool.command)
        assertEquals("not interactive", tool.output)
        val pending = conversation.pendingQuestions!!
        assertEquals("q1", pending.callId)
        assertEquals(2, pending.questions.size)
        assertEquals(false to true, pending.questions[0].multiSelect to pending.questions[1].multiSelect)
        // Hidden once the user replies.
        say("Release", "u1", "user_message")
        assertNull(conversation.pendingQuestions)
    }

    @Test fun claudesCommands() {
        fun result(text: String): ToolCall {
            add("""{"sessionUpdate":"tool_call_update","toolCallId":"c","rawInput":{"command":"ls"},"content":[{"type":"content","content":{"type":"text","text":"$text"}}]}""")
            return item(0)
        }
        assertEquals("one\ntwo" to null, result("```console\\none\\ntwo\\n```").run { output to exitCode })
        assertEquals("one\n```x```" to null, result("````\\none\\n```x```\\n````").run { output to exitCode })
        assertEquals("see ```x```" to null, result("see ```x```").run { output to exitCode })
        assertEquals("1\n2" to 1, result("```\\nExit code 1\\n1\\n2\\n```").run { output to exitCode })
        assertEquals("" to 2, result("```\\nExit code 2\\n```").run { output to exitCode })
    }

    @Test fun edits() {
        add("""{"sessionUpdate":"tool_call","toolCallId":"c","kind":"edit","status":"completed","content":[
            {"type":"diff","path":"/p/a","oldText":"1\n2\n3\n4\n","newText":"1\nx\ny\n4\n"},{"type":"diff","path":"/p/b","newText":"n\n"}]}""")
        val (a, b) = item<ToolCall>(0).diffs
        assertEquals(listOf("/p/a", 2, 2), listOf(a.path, a.added, a.removed))
        assertEquals(listOf("/p/b", null, 1, 0), listOf(b.path, b.parts.single().old, b.added, b.removed))
    }

    @Test fun tellsWhatChanged() {
        fun call(id: String, status: String) = add("""{"sessionUpdate":"tool_call","toolCallId":"$id","status":"$status"}""")
        changed(9, running = false)
        assertEquals(0, conversation.takeChanged())
        say("a")
        assertEquals(0, conversation.takeChanged())
        assertEquals(1, conversation.takeChanged())
        call("x", "in_progress")
        say("b")
        assertEquals(1, conversation.takeChanged())
        say("c")
        assertEquals(2, conversation.takeChanged())
        changed(9, running = true)
        assertEquals(1, conversation.takeChanged()) // it no longer looks abandoned
        call("x", "completed")
        say("d")
        assertEquals(1, conversation.takeChanged())
        ask("r")
        conversation.takeChanged()
        changed(conversation.lastSeq, running = false)
        assertEquals(3, conversation.takeChanged())
        conversation.apply(Update.Reset)
        assertEquals(0, conversation.takeChanged())
    }

    @Test fun summariesSurviveStorage() {
        for (folder in listOf(null, "", "a/b")) {
            val session = Session("s", "/p", null, "2026", 5, true, 2, folder, folder?.let { "M" }, folder?.let { "High" }, folder == "", pendingMessages = folder?.let { listOf("m1", "m2") })
            assertEquals(session, Session.fromJson(session.toJson()))
        }
    }

    @Test fun plans() {
        add("""{"sessionUpdate":"tool_call","toolCallId":"c","name":"update_steps","rawInput":{"steps":[
            {"status":"done","title":"one"},{"status":"in_progress","title":"two"},{"status":"pending","title":"three"}]}}""")
        assertEquals(listOf("one DONE", "two RUNNING", "three WAITING"), conversation.plan.map { "${it.title} ${it.status}" })
        assertEquals(0, conversation.items.size)
        add("""{"sessionUpdate":"plan","entries":[{"content":"x","priority":"high","status":"completed"}]}""")
        assertEquals("x DONE", conversation.plan.single().let { "${it.title} ${it.status}" })
    }

    private fun ask(id: String) = add("""{"sessionUpdate":"_yond/permission_requested","requestId":"$id","toolCall":{"title":"rm"},"options":[
        {"optionId":"allow","name":"Allow","kind":"allow_once"},{"optionId":"deny","name":"Deny","kind":"reject_once"}]}""")

    @Test fun permissions() {
        ask("r1")
        ask("r2")
        val request = conversation.waiting!!
        assertEquals("r1 rm Allow true Deny false", request.run { "$requestId ${call.title} " + options.joinToString(" ") { "${it.name} ${it.allows}" } })
        add("""{"sessionUpdate":"_yond/permission_resolved","requestId":"r1","outcome":{"outcome":"selected","optionId":"deny"}}""")
        assertEquals("Deny", request.answer?.name)
        assertEquals("r2", conversation.waiting?.requestId)
        add("""{"sessionUpdate":"_yond/permission_resolved","requestId":"r2","outcome":{"outcome":"cancelled"}}""")
        assertNull(conversation.waiting)
    }

    @Test fun permissionsNobodyWaitsForAnyMore() { // the daemon was killed
        ask("r1")
        changed(1, running = true, permissions = 1)
        assertEquals("r1", conversation.waiting?.requestId)
        ask("r2")
        changed(1, running = true) // from before r2
        assertEquals("r2", conversation.waiting?.requestId)
        changed(2, running = false)
        assertNull(conversation.waiting)
    }

    @Test fun aTurnEndsOnlyWithItsLastWords() {
        changed(0, running = false)
        assertTrue(conversation.complete)
        changed(1, running = true)
        say("a")
        assertFalse(conversation.isFinal(0))
        changed(2, running = false) // overtakes the event
        assertTrue(conversation.running)
        say("b")
        assertFalse(conversation.running)
        assertTrue(conversation.isFinal(0))
    }

    @Test fun completeOnceTheHistoryIsHere() {
        changed(2, running = false)
        say("a")
        assertFalse(conversation.complete)
        say("b")
        assertTrue(conversation.complete)
        conversation.apply(Update.Reset)
        assertEquals(0, conversation.items.size)
        assertFalse(conversation.complete)
    }

    @Test fun endings() {
        add("""{"sessionUpdate":"_yond/turn_ended","stopReason":"end_turn"}""")
        assertEquals(0, conversation.items.size)
        add("""{"sessionUpdate":"_yond/turn_ended","stopReason":"error","error":{"code":1,"message":"quota"}}""")
        assertEquals("error quota", item<Ending>(0).run { "$reason $error" })
    }

    @Test fun messageStatusTracksPendingAndProcessed() {
        changed(0, running = false)
        say("first", "m1", "user_message")
        conversation.apply(Update.Changed(Session("s", "/p", "T", "", seq, true, 0, pendingMessages = listOf("m1"))))
        assertEquals(Message.Status.PENDING, conversation.messageStatus(item(0)))
        // Once the agent responds to m1, m1 is processed even while its turn is still running.
        say("working on first", "a1")
        assertEquals(Message.Status.PROCESSED, conversation.messageStatus(item(0)))
        // A second message queued while m1's turn is still open stays pending even when more output for m1 arrives.
        say("second", "m2", "user_message")
        conversation.apply(Update.Changed(Session("s", "/p", "T", "", seq, true, 0, pendingMessages = listOf("m1", "m2"))))
        assertEquals(Message.Status.PENDING, conversation.messageStatus(item(2)))
        say("still working on first", "a2")
        assertEquals(Message.Status.PENDING, conversation.messageStatus(item(2)))
        // Once m1's turn ends and the agent responds to m2, m2 becomes processed.
        add("""{"sessionUpdate":"_yond/turn_ended","stopReason":"end_turn","messageId":"m1"}""")
        assertEquals(Message.Status.PENDING, conversation.messageStatus(item(2)))
        say("now answering second", "a3")
        assertEquals(Message.Status.PROCESSED, conversation.messageStatus(item(2)))
        // A message cancelled before the agent responds is neither pending nor processed.
        say("third", "m3", "user_message")
        add("""{"sessionUpdate":"_yond/turn_ended","stopReason":"cancelled","messageId":"m3"}""")
        assertEquals(Message.Status.NONE, conversation.messageStatus(item(5)))

        // Imported history + active turn with reply + queued follow-up reconciles accurately.
        val imported = Conversation()
        imported.apply(Update.Changed(Session("s", "/p", "T", "", 5, true, 0, pendingMessages = listOf("live1", "live2"))))
        imported.apply(Update.Event(1, Json.parseToJsonElement("""{"sessionUpdate":"user_message_chunk","content":{"type":"text","text":"old"}}""").jsonObject))
        imported.apply(Update.Event(2, Json.parseToJsonElement("""{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"reply"}}""").jsonObject))
        imported.apply(Update.Event(3, Json.parseToJsonElement("""{"sessionUpdate":"user_message_chunk","messageId":"live1","content":{"type":"text","text":"now"}}""").jsonObject))
        imported.apply(Update.Event(4, Json.parseToJsonElement("""{"sessionUpdate":"tool_call","toolCallId":"t1","title":"run","status":"in_progress"}""").jsonObject))
        imported.apply(Update.Event(5, Json.parseToJsonElement("""{"sessionUpdate":"user_message_chunk","messageId":"live2","content":{"type":"text","text":"queued"}}""").jsonObject))
        assertEquals(Message.Status.PROCESSED, imported.messageStatus(imported.items[0] as Message))
        assertEquals(Message.Status.PROCESSED, imported.messageStatus(imported.items[2] as Message))
        assertEquals(Message.Status.PENDING, imported.messageStatus(imported.items[4] as Message))
    }

    @Test fun nonsenseIsIgnored() {
        for (json in listOf("{}", """{"sessionUpdate":"new_thing"}""", """{"sessionUpdate":"tool_call"}""", """{"sessionUpdate":5}""",
            """{"sessionUpdate":"plan","entries":"x"}""", """{"sessionUpdate":"_yond/permission_requested"}""")) add(json)
        assertEquals(0, conversation.items.size)
        add("""{"sessionUpdate":"tool_call","toolCallId":"c","content":["x",{"type":"diff"}],"rawInput":"text","status":"new"}""")
        assertEquals(1, conversation.items.size)
    }
}
