package app.yond

import app.yond.core.Attachment
import app.yond.core.Block
import app.yond.core.Client
import app.yond.core.ConnectionException
import app.yond.core.RpcException
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackendTest {
    @get:Rule val temporary = TemporaryFolder()
    private val daemon = Daemon()
    private val store = MemoryStore()

    @After fun stop() = daemon.close()

    private suspend fun until(what: String, condition: () -> Boolean) {
        withTimeoutOrNull(10_000) { while (!condition()) delay(5) } ?: throw AssertionError("not in time: $what")
    }

    /** Runs the app, as it were. Ends like a killed process. */
    private fun app(pair: Boolean = false, block: suspend CoroutineScope.(Backend) -> Unit) = runBlocking {
        val job = Job()
        val backend = Backend(store, temporary.root, CoroutineScope(coroutineContext + job), lingerMs = 50)
        try {
            if (pair) backend.pair(daemon.link(), "test")
            block(backend)
        } finally {
            backend.setWanted(false)
            delay(100)
            job.cancelAndJoin()
        }
    }

    private fun Chat.texts() = rows.map {
        when (it) {
            is Row.User -> "> ${it.text}" + if (it.sending) " …" else ""
            is Row.Said -> (it.block as Block.Paragraph).text.text
            is Row.Call -> "* ${it.title} ${it.result}".trimEnd()
            is Row.CallGroup -> "* ${it.title} ${it.result}".trimEnd()
            is Row.Note -> "- ${it.text}"
            is Row.Pictures -> "# " + it.pictures.joinToString { picture -> picture.path?.substringAfterLast('/') ?: "blob" } + if (it.sending) " …" else ""
        }
    }
    private val path get() = daemon.project.path

    @Test fun aConversationAndItsCache() {
        daemon.start()
        var id = ""
        app(pair = true) { backend ->
            backend.setWanted(true)
            val chat = backend.chat(null, path)
            assertFalse(chat.loading)
            chat.send("hello")
            assertEquals(listOf("> hello …"), chat.texts())
            until("the answer") { chat.texts() == listOf("> hello", "you said hello") && !chat.running }
            until("the list") { backend.sessions.value?.any { it.id == chat.id && it.title == "A title" } == true }
            id = chat.id!!
            assertTrue(chat === backend.chat(id, path))
        }
        daemon.stop()
        app { backend -> // offline
            backend.setWanted(true)
            until("the stored list") { backend.sessions.value?.any { it.id == id } == true }
            val chat = backend.chat(id, path)
            until("the stored conversation") { chat.texts() == listOf("> hello", "you said hello") }
            until("offline") { (backend.state.value as? Client.State.Offline)?.final == false }
            chat.stop()
            until("an error") { chat.error == "Not connected." }
            chat.send("again")
            assertEquals("> again …", chat.texts().last())
            chat.release() // it is still sent
            daemon.start()
            until("its arrival") { "> again" in chat.texts() }
        }
        app { backend -> // only what is new is asked for, and nothing is there twice
            backend.setWanted(true)
            val chat = backend.chat(id, path)
            until("everything") { chat.texts() == listOf("> hello", "you said hello", "> again", "you said again") }
        }
    }

    /** What the listener is told has to add up to what there is. */
    private class Screen(private val chat: Chat) : Chat.Listener {
        val sizes = ArrayList<Int>()
        val states = ArrayList<String>()
        val changes = ArrayList<Change>()
        override fun onRows(change: Change) {
            changes += change
            sizes += (sizes.lastOrNull() ?: 0) - change.removed + change.inserted
            assertEquals(chat.rows.size, sizes.last())
        }
        override fun onStatus() {
            val state = if (chat.reading) "reading" else if (chat.fetching) "fetching" + if (chat.fetched != null) " %" else "" else if (chat.loading) "waiting" else "there"
            if (states.lastOrNull() != state) states += state
        }
    }

    @Test fun aLongConversation() {
        daemon.start()
        var id = ""
        app(pair = true) { backend ->
            backend.setWanted(true)
            val chat = backend.chat(null, path)
            chat.send("hello")
            until("an answer") { chat.texts().lastOrNull() == "you said hello" && !chat.running }
            id = chat.id!!
            chat.release()
        }
        daemon.fill(id, 1500)
        app { backend -> // it has the old beginning in its cache, and much is new
            val chat = backend.chat(id, path)
            val screen = Screen(chat).also { chat.listener = it }
            until("the old") { chat.texts().lastOrNull() == "you said hello" }
            backend.setWanted(true)
            until("the new") { chat.texts().lastOrNull() == "answer 1499" }
            assertEquals(2, screen.sizes.filter { it > 0 }.distinct().size) // nothing between
            assertTrue("${screen.states}", "fetching %" in screen.states && !chat.fetching && !chat.loading)
            assertTrue("${chat.rows.size}", chat.hasOlder && chat.rows.size < 1500)
            chat.release()
        }
        daemon.stop()
        app { backend -> // without a connection
            val chat = backend.chat(id, path)
            val screen = Screen(chat).also { chat.listener = it }
            assertTrue(chat.loading && chat.reading)
            until("the end") { !chat.loading }
            assertEquals(listOf("reading", "there"), screen.states.distinct())
            val group = chat.rows.last { it is Row.CallGroup } as Row.CallGroup
            chat.toggle(group)
            val call = chat.rows.last { it is Row.Call } as Row.Call
            chat.toggle(call)
            while (chat.hasOlder) {
                val before = chat.rows.size
                screen.changes.clear()
                chat.loadOlder()
                chat.loadOlder() // once is enough
                until("more") { chat.rows.size > before }
                assertEquals(listOf(Change(0, 0, chat.rows.size - before)), screen.changes) // so that what is visible stays
            }
            assertEquals(
                (0 until 1499).flatMap { listOf("> question $it", "* 2 tool executions", "answer $it") } +
                    listOf("> question 1499", "* 2 tool executions", "* run a1499", "* run b1499", "answer 1499"),
                chat.texts(),
            )
            assertEquals(listOf("run b1499"), chat.rows.filter { it is Row.Call && it.lines.isNotEmpty() }.map { (it as Row.Call).title })
            chat.release()
        }
        daemon.sayInTerminal(id, "more") // the agent's own history is short, so this replaces all
        daemon.start()
        app { backend ->
            backend.setWanted(true)
            val chat = backend.chat(id, path)
            Screen(chat).also { chat.listener = it }
            until("what was replaced") { chat.texts().lastOrNull() == "answer to more" }
            assertFalse(chat.hasOlder || chat.fetching)
            assertEquals("> hello", chat.texts().first())
            chat.release()
        }
    }

    /** The connection goes in the middle, and the next one goes on from there. */
    @Test fun fetchingInPieces() {
        daemon.start()
        var id = ""
        app(pair = true) { backend ->
            backend.setWanted(true)
            val chat = backend.chat(null, path)
            chat.send("hello")
            until("an answer") { chat.texts().lastOrNull() == "you said hello" && !chat.running }
            id = chat.id!!
            daemon.fill(id, 3000)
            chat.release()
        }
        app { backend ->
            backend.setWanted(true)
            val chat = backend.chat(id, path)
            until("some") { chat.fetching }
            backend.setWanted(false)
            until("no connection") { !chat.fetching }
            backend.setWanted(true)
            until("all") { chat.texts().lastOrNull() == "answer 2999" && !chat.fetching }
            while (chat.hasOlder) {
                val before = chat.rows.size
                chat.loadOlder()
                until("more") { chat.rows.size > before }
            }
            assertEquals(9_000, chat.rows.size)
            chat.release()
        }
    }

    @Test fun pictures() {
        fun png(color: Int) = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(900, 600, BufferedImage.TYPE_INT_RGB).apply { setRGB(0, 0, color) }, "png", it) }.toByteArray()
        daemon.start()
        val shot = File(daemon.project, "shot.png").apply { writeBytes(png(1)) }
        var id = ""
        app(pair = true) { backend ->
            backend.setWanted(true)
            val chat = backend.chat(null, path)
            val sent = Attached(Attachment("image/png", png(2)))
            chat.attach(sent)
            chat.attach(sent) // once is enough
            chat.attach(Attached(Attachment("image/png", png(3))))
            chat.detach(chat.attached.last())
            assertEquals(listOf(sent), chat.attached)
            chat.send("hello")
            assertEquals(listOf("> hello …", "# blob …"), chat.texts())
            assertEquals(emptyList<Attached>(), chat.attached)
            until("the answer") { chat.texts() == listOf("> hello", "# blob", "you said hello +1") && !chat.running }
            id = chat.id!!
            assertEquals(sent.picture, (chat.rows[1] as Row.Pictures).pictures.single())
            assertTrue(backend.picture(id, sent.picture).contentEquals(sent.data.data))

            chat.send("look")
            until("the pictures") { !chat.running && chat.texts().last() == "Done." }
            assertEquals(listOf("> look", "* shot.png", "# shot.png", "See the wide one and one that is gone.", "# a wide.png, gone.png", "Done."), chat.texts().drop(3))
            val picture = (chat.rows[5] as Row.Pictures).pictures.single()
            val small = backend.thumbnail(id, picture)
            assertTrue(backend.picture(id, picture).contentEquals(shot.readBytes()))
            assertEquals("RIFF", String(small, 0, 4)) // WebP
            shot.delete()
            assertTrue(small.contentEquals(backend.thumbnail(id, picture))) // it was there when we first looked
            val gone = (chat.rows[7] as Row.Pictures).pictures.last()
            for (missing in listOf(picture, gone)) assertEquals("The picture is no longer there.", runCatching { backend.picture(id, missing) }.exceptionOrNull()?.message)

            // One that waits goes on with the next connection.
            val blob = (chat.rows[1] as Row.Pictures).pictures.single()
            backend.setWanted(false)
            until("the connection to end") { backend.client.value == null }
            val waiting = async { backend.thumbnail(id, blob) }
            delay(50)
            assertFalse(waiting.isCompleted)
            backend.setWanted(true)
            assertTrue(waiting.await().isNotEmpty())
            val files = File(temporary.root, backend.server.value!!.id).walk().filter { it.parentFile!!.name.endsWith(".pictures") }
            assertEquals(2, files.count())
            backend.delete(id)
            until("the files to go") { files.none() }
        }
    }

    @Test fun settings() {
        daemon.start()
        app(pair = true) { backend ->
            backend.setWanted(true)
            fun Chat.now() = settings?.associate { it.id to it.value }?.minus("_yond/accept_all")?.minus("_yond/coalesce")
            val chat = backend.chat(null, path)
            chat.loadSettings()
            until("the connection") { chat.error != null || chat.settings != null }
            if (chat.settings == null) { // it had yet to come
                until("the connection") { backend.state.value is Client.State.Connected }
                chat.loadSettings()
            }
            until("the settings") { chat.now() == mapOf("model" to "gemini-4-neon", "thought_level" to "high", "mode" to "accept-edits") }
            chat.choose("model", "claude")
            assertTrue(chat.choosing)
            until("the change") { chat.now() == mapOf("model" to "claude", "thought_level" to "low", "mode" to "accept-edits") && !chat.choosing }
            until("the model") { chat.model == "Claude · Low" }
            chat.choose("thought_level", "high")
            until("an error") { chat.error == "No such choice" && !chat.choosing }
            chat.send("hello")
            until("the answer") { chat.texts() == listOf("> hello", "you said hello") && !chat.running }
            chat.release(done = true)

            val unused = backend.chat(null, path)
            until("another") { unused.id != null && backend.sessions.value.orEmpty().size == 2 }
            unused.release(done = true)
            delay(100)
            // A new thread stays even if closed before sending the first message.
            assertEquals(setOf(chat.id, unused.id), backend.sessions.value.orEmpty().map { it.id }.toSet())
        }
    }

    @Test fun renaming() {
        daemon.start()
        app(pair = true) { backend ->
            backend.setWanted(true)
            val chat = backend.chat(null, path)
            until("started") { chat.id != null }
            chat.rename("My thread")
            until("renamed") { chat.title == "My thread" && backend.sessions.value?.any { it.id == chat.id && it.title == "My thread" } == true }
            chat.send("hello")
            until("answered") { chat.texts() == listOf("> hello", "you said hello") && !chat.running }
            assertEquals("My thread", chat.title)
            backend.rename(chat.id!!, "Updated title")
            until("updated") { chat.title == "Updated title" }
        }
    }

    @Test fun questions() {
        daemon.start()
        app(pair = true) { backend ->
            backend.setWanted(true)
            val chat = backend.chat(null, path)
            chat.send("work")
            until("a question") { chat.question != null }
            val question = chat.question!!
            assertEquals("cat a.txt", chat.describe(question).title)
            assertEquals("Look", chat.plan.first().title)
            chat.answer(question, question.options[0])
            assertNull(chat.question)
            until("the end") { !chat.running && chat.texts().last() == "All done." }
            val shown = listOf("> work", "* cat a.txt", "- Allow: cat a.txt", "* Edit /p/a.txt +1 -1", "All done.")
            assertEquals(shown, chat.texts())
            backend.showThoughts = true
            assertEquals(shown.take(1) + "Hmm." + shown.drop(1), chat.texts())
            assertTrue(store.showThoughts)
            backend.showThoughts = false
            assertEquals(shown, chat.texts())
            chat.send("wait")
            until("work") { chat.running }
            chat.stop()
            until("the stop") { chat.texts().last() == "- Stopped." }
        }
    }

    @Test fun deleting() {
        daemon.start()
        app(pair = true) { backend ->
            backend.setWanted(true)
            val chat = backend.chat(null, path)
            chat.send("hello")
            until("the answer") { chat.texts().size == 2 && !chat.running }
            val id = chat.id!!
            fun files() = temporary.root.walk().filter { it.name == "$id.jsonl" }.count()
            until("the list") { backend.sessions.value?.any { it.id == id } == true }
            assertEquals(1, files())
            backend.delete(id)
            until("its end") { chat.isDeleted && backend.sessions.value!!.none { it.id == id } && files() == 0 }
        }
    }

    @Test fun whatCannotBeSentComesBack() {
        daemon.start()
        app(pair = true) { backend ->
            backend.setWanted(true)
            val chat = backend.chat(null, "/no/such/folder")
            chat.send("hello")
            until("the error") { chat.error != null }
            assertTrue(chat.error!!, "Not a folder" in chat.error!!)
            assertEquals("hello", chat.takeReturned())
            assertEquals(emptyList<Row>(), chat.rows)
        }
    }

    @Test fun refreshing() {
        daemon.start()
        app(pair = true) { backend ->
            backend.setWanted(true)
            until("the list") { backend.sessions.value != null }
            backend.refresh()
            daemon.stop()
            until("offline") { backend.state.value is Client.State.Offline }
            delay(2_000) // the waits between tries get longer
            assertTrue(runCatching { backend.refresh() }.exceptionOrNull() is ConnectionException)
            daemon.start()
            backend.refresh()
            until("the connection") { backend.state.value is Client.State.Connected }
        }
    }

    @Test fun pairing() {
        daemon.start()
        app(pair = true) { backend ->
            assertNull(backend.client.value)
            backend.setWanted(true)
            until("the connection") { backend.state.value is Client.State.Connected }
            backend.setWanted(false)
            backend.setWanted(true)
            delay(100)
            assertTrue(backend.state.value is Client.State.Connected) // a short absence does no harm
            backend.setWanted(false)
            until("the end of it") { backend.client.value == null && backend.state.value == null }
            backend.setWanted(true)
            until("the list") { backend.sessions.value != null }
            val link = daemon.link()
            backend.pair(link, "again")
            assertTrue(runCatching { backend.pair(link, "used") }.exceptionOrNull() is RpcException)
            until("the list again") { backend.sessions.value != null }
            backend.unpair()
            assertNull(store.server)
            assertNull(backend.sessions.value)
            until("nothing left") { temporary.root.list()!!.isEmpty() }
        }
    }
}
