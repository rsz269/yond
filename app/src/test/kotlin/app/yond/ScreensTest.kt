package app.yond

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Looper
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.RadioButton
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.yond.ui.connectionProblem
import app.yond.core.Client
import app.yond.core.Banner
import app.yond.ui.ConversationActivity
import app.yond.ui.PairActivity
import app.yond.ui.PictureActivity
import app.yond.ui.SessionsActivity
import app.yond.ui.TableView
import app.yond.ui.Thumbnail
import app.yond.ui.ZoomView
import app.yond.ui.decodePicture
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

/** The screens, as Android itself lays them out and draws them, with the real daemon behind. Pictures go to build/screens. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w400dp-h800dp-xhdpi")
class ScreensTest {
    private val daemon = Daemon(sandbox = true)
    private val open = ArrayList<ActivityController<out Activity>>()

    @After fun stop() {
        for (each in open.reversed()) each.pause().stop().destroy()
        daemon.close()
    }

    private fun until(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            if (System.nanoTime() > deadline) throw AssertionError("not in time: $what\n" + open.joinToString("\n---\n") { texts(it.get()) })
            Thread.sleep(5)
        }
    }

    private fun <A : Activity> start(type: Class<A>, intent: Intent? = null): A {
        open.lastOrNull()?.pause()
        val started = Robolectric.buildActivity(type, intent).also { open += it }.setup()
        open.getOrNull(open.size - 2)?.stop()
        return started.get()
    }

    private fun views(view: View): List<View> =
        if (view.visibility != View.VISIBLE) emptyList() else listOf(view) + ((view as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { views(group.getChildAt(it)) } } ?: emptyList())
    private fun texts(activity: Activity) = views(activity.window.decorView).filterIsInstance<TextView>().joinToString("\n") { it.text }
    private fun shows(activity: Activity, text: String) = until(text) { text in texts(activity) }
    private fun tap(activity: Activity, text: String) =
        assertTrue(views(activity.window.decorView).filterIsInstance<TextView>().last { text in it.text }.let { view -> generateSequence<View>(view) { it.parent as? View }.first { it.hasOnClickListeners() }.performClick() })
    private fun type(activity: Activity, text: String) {
        activity.findViewById<EditText>(R.id.input).setText(text)
        activity.findViewById<View>(R.id.send).performClick()
    }

    private fun picture(activity: Activity, name: String) {
        shadowOf(Looper.getMainLooper()).idle()
        val view = activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File("build/screens").apply { mkdirs() }.resolve("$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }

    private fun pairByLink(): SessionsActivity {
        val link = daemon.link()
        val uri = "yond://pair?host=${link.host}:${link.port}&code=${link.code}&fp=${link.fingerprint}"
        val pairing = start(PairActivity::class.java, Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
        shows(pairing, "This link is for 127.0.0.1")
        picture(pairing, "pair")
        pairing.findViewById<View>(R.id.pair).performClick()
        until("pairing") { pairing.isFinishing }
        return start(SessionsActivity::class.java)
    }

    private fun newConversation(sessions: Activity): AlertDialog {
        val before = ShadowDialog.getLatestDialog()
        shadowOf(sessions).clickMenuItem(1)
        until("the folders") { ShadowDialog.getLatestDialog() !== before }
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    private fun follow(activity: Activity): Intent = shadowOf(activity).nextStartedActivity

    @Test fun fromPairingToAnAnswer() {
        val first = start(SessionsActivity::class.java)
        shows(first, "Talk to the coding agent")
        picture(first, "unpaired")
        daemon.start()
        val sessions = pairByLink()
        shows(sessions, "No conversations yet")

        newConversation(sessions).getButton(AlertDialog.BUTTON_NEUTRAL).performClick() // to type a folder
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        views(dialog.window!!.decorView).filterIsInstance<EditText>().single().setText("project")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val conversation = start(ConversationActivity::class.java, follow(sessions))
        shows(conversation, "What should the agent do?")

        type(conversation, "work")
        shows(conversation, "Step 1 of 2: Look")
        shows(conversation, "Deny")
        picture(conversation, "question")
        tap(conversation, "Allow")
        shows(conversation, "All done.")
        until("the end") { conversation.findViewById<View>(R.id.stop).visibility == View.GONE }
        for (text in listOf("work", "▸ cat a.txt", "Allow: cat a.txt", "▸ Edit /p/a.txt", "+1 -1", "Gemini Neon · High", "Context 8%")) assertTrue(text, text in texts(conversation))
        assertTrue("one\ntwo" !in texts(conversation) && "2 + 2" !in texts(conversation))
        shows(conversation, "Session 5%")
        shows(conversation, "Week 90%")
        picture(conversation, "work")
        conversation.findViewById<View>(R.id.usage).performClick()
        val usage = views((ShadowDialog.getLatestDialog() as AlertDialog).window!!.decorView).filterIsInstance<TextView>().joinToString("\n") { it.text }
        for (text in listOf("79,041 of 1,048,576 tokens", "Weekly limit: 90% used\nResets ")) assertTrue(usage, text in usage)
        ShadowDialog.getLatestDialog().dismiss()
        tap(conversation, "▸ cat a.txt")
        shows(conversation, "▾ cat a.txt")
        shows(conversation, "one\ntwo")
        tap(conversation, "▸ Edit")
        shows(conversation, "2 + 2")
        picture(conversation, "work-open")
        tap(conversation, "▾ cat a.txt")
        until("it to close") { "one\ntwo" !in texts(conversation) }
        assertEquals("", conversation.findViewById<EditText>(R.id.input).text.toString())

        // Turning the phone keeps it all.
        open.last().recreate()
        val turned = open.last().get()
        shows(turned, "All done.")

        open.last().pause().stop().destroy()
        open.removeAt(open.lastIndex)
        open.last().restart().start().resume()
        shows(sessions, "A title")
        until("the folder") { "project" in texts(sessions).lines() }
        assertTrue(daemon.home.path !in texts(sessions))
        picture(sessions, "sessions")
        assertTrue("●" !in texts(sessions))
        tap(sessions, "A title")
        val opening = follow(sessions)
        val terminal = daemon.terminal(opening.getStringExtra("id")!!)
        shows(sessions, "● Open in a terminal · fake · ")
        picture(sessions, "sessions")
        terminal.outputStream.close()
        until("the terminal to close") { "●" !in texts(sessions) }
        daemon.stop()
        val again = start(ConversationActivity::class.java, opening)
        shows(again, "All done.")
        until("offline") { "Cannot reach" in again.actionBar!!.subtitle }
    }

    @Test fun scanningWithoutGooglePlay() {
        val pairing = start(PairActivity::class.java)
        repeat(2) {
            pairing.findViewById<TextView>(R.id.status).text = ""
            pairing.findViewById<View>(R.id.scan).performClick()
            shows(pairing, "You can paste the link instead.")
        }
        picture(pairing, "scan")
    }

    @Test fun linksThatAreNotWhole() {
        val pairing = start(PairActivity::class.java)
        for ((text, answer) in listOf("yond://pair?host=192.168.1.18:7458" to "Part of the link is missing", "https://example.com" to "not a pairing link")) {
            pairing.findViewById<EditText>(R.id.link).setText(text)
            pairing.findViewById<View>(R.id.pair).performClick()
            shows(pairing, answer)
        }
    }

    @Test fun longTitles() {
        daemon.start()
        pairByLink()
        val conversation = start(ConversationActivity::class.java, ConversationActivity.intent(RuntimeEnvironment.getApplication(), daemon.project.path))
        type(conversation, "long")
        shows(conversation, "All done.")
        shows(conversation, "Week 90%")
        picture(conversation, "long")
        val titles = views(conversation.window.decorView).filterIsInstance<TextView>().filter { it.text.startsWith("▸") }
        assertEquals(2, titles.size)
        for (title in titles) assertTrue(title.text.toString(), title.lineCount == 1 && title.layout.getEllipsisCount(0) > 0)
        for (result in listOf("exit code 1", "+1 -1")) assertTrue(result in texts(conversation))
        tap(conversation, "▸ cd some")
        shows(conversation, "--continue --quiet")
    }

    @Test fun olderConversations() {
        val sessions = listOf("first", "second").joinToString { """"$it": {"cwd": "${daemon.project}", "title": "The $it", "history": []}""" }
        File(daemon.home, "prj/agent.json").writeText("""{"starts": 0, "sessions": {$sessions}}""")
        daemon.start()
        val list = pairByLink()
        shows(list, "▸ 2 older conversations")
        assertTrue("The first" !in texts(list) && "No conversations" !in texts(list))
        tap(list, "2 older")
        shows(list, "The first")
        shows(list, "▾ 2 older conversations")
        picture(list, "older")
        open.last().recreate() // turning the phone keeps it open
        val turned = open.last().get()
        shows(turned, "The second")
        tap(turned, "2 older")
        until("them to hide") { "The second" !in texts(turned) }
        val terminal = daemon.terminal("first") // no longer inactive
        shows(turned, "▸ 1 older conversation")
        shows(turned, "● Open in a terminal")
        terminal.outputStream.close()
    }

    @Test fun besideATerminal() {
        daemon.start()
        pairByLink()
        val conversation = start(ConversationActivity::class.java, ConversationActivity.intent(RuntimeEnvironment.getApplication(), daemon.project.path))
        type(conversation, "hello")
        shows(conversation, "you said hello")
        val terminal = daemon.terminal("s1")
        shows(conversation, "Read-only: a terminal")
        for (id in listOf(R.id.input, R.id.send)) assertEquals(View.GONE, conversation.findViewById<View>(id).visibility)
        daemon.sayInTerminal("s1", "one")
        tap(conversation, "Refresh")
        shows(conversation, "answer to one")
        assertEquals(1, texts(conversation).split("you said hello").size - 1)
        picture(conversation, "terminal")
        daemon.sayInTerminal("s1", "two")
        terminal.outputStream.close()
        shows(conversation, "answer to two")
        until("the input") { conversation.findViewById<View>(R.id.input).visibility == View.VISIBLE }
        assertTrue("Read-only" !in texts(conversation))
        type(conversation, "three")
        shows(conversation, "you said three")

        // The same from the cache.
        open.last().pause().stop().destroy()
        open.removeAt(open.lastIndex)
        daemon.stop()
        val again = start(ConversationActivity::class.java, conversation.intent.putExtra("id", "s1"))
        shows(again, "you said three")
        for (text in listOf("you said hello", "answer to one", "answer to two")) assertEquals(text, 2, texts(again).split(text).size)
    }

    private fun paint(width: Int, height: Int, color: Int, format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).run {
            drawColor(color)
            drawCircle(width / 2f, height / 2f, minOf(width, height) / 3f, Paint().apply { this.color = Color.WHITE })
        }
        return ByteArrayOutputStream().also { bitmap.compress(format, 90, it) }.toByteArray()
    }
    private fun thumbnails(activity: Activity, parent: Int) =
        views(activity.window.decorView).filterIsInstance<Thumbnail>().filter { (it.parent as View).id == parent }

    @Test fun pictures() {
        daemon.start()
        File(daemon.project, "shot.png").writeBytes(paint(540, 1200, Color.rgb(40, 90, 160)))
        File(daemon.project, "a wide.png").writeBytes(paint(1600, 900, Color.rgb(160, 90, 40)))
        pairByLink()
        val conversation = start(ConversationActivity::class.java, ConversationActivity.intent(RuntimeEnvironment.getApplication(), daemon.project.path))

        conversation.findViewById<View>(R.id.attach).performClick()
        val choosing = shadowOf(conversation).nextStartedActivityForResult
        assertEquals(MediaStore.ACTION_PICK_IMAGES, choosing.intent.action)
        val chosen = listOf(paint(3000, 1500, Color.RED), paint(300, 600, Color.TRANSPARENT), "no picture".toByteArray()).mapIndexed { i, data ->
            Uri.parse("content://pictures/$i").also { shadowOf(conversation.contentResolver).registerInputStream(it, data.inputStream()) }
        }
        val clip = ClipData.newRawUri(null, chosen[0]).apply { chosen.drop(1).forEach { addItem(ClipData.Item(it)) } }
        shadowOf(conversation).receiveResult(choosing.intent, Activity.RESULT_OK, Intent().apply { clipData = clip })
        until("the attached") { thumbnails(conversation, R.id.attached).count { it.isLoaded } == 2 }
        until("the complaint") { ShadowToast.getTextOfLatestToast() == "This picture cannot be read." }
        picture(conversation, "attached")
        thumbnails(conversation, R.id.attached)[1].performClick()
        until("one to go") { thumbnails(conversation, R.id.attached).size == 1 }
        conversation.findViewById<View>(R.id.send).performClick() // without text
        shows(conversation, "you said  +1")
        until("what was sent") { thumbnails(conversation, R.id.pictures).count { it.isLoaded } == 1 }
        assertEquals(0, thumbnails(conversation, R.id.attached).size)

        type(conversation, "look")
        shows(conversation, "gone.png\nnot available")
        until("the pictures") { thumbnails(conversation, R.id.pictures).count { it.isLoaded } == 3 }
        until("the end") { conversation.findViewById<View>(R.id.stop).visibility == View.GONE }
        picture(conversation, "pictures")
        val (sent, tall, wide) = thumbnails(conversation, R.id.pictures)
        for ((view, ratio) in listOf(sent to 2f, wide to 16f / 9)) assertEquals(ratio, view.width.toFloat() / view.height, 0.02f)
        assertTrue(tall.width < tall.height)

        for ((thumbnail, width) in listOf(wide to 1600, sent to 2400)) { // which was 3000
            thumbnail.performClick()
            val whole = start(PictureActivity::class.java, follow(conversation))
            val view = whole.findViewById<ZoomView>(R.id.picture)
            until("the whole picture") { (view.drawable as? BitmapDrawable)?.bitmap?.width == width && "Loading" !in texts(whole) }
            view.zoom(4f, 0f, 400f)
            picture(whole, "picture-$width")
            assertEquals(4f, view.zoom)
            val at = FloatArray(9).also { view.imageMatrix.getValues(it) }
            assertEquals(0f, at[Matrix.MTRANS_X], 0.01f)
            view.zoom(0.1f, 50f, 50f)
            assertEquals(1f, view.zoom)
            if (width == 1600) assertTrue("a wide.png" in texts(whole))
            open.last().pause().stop().destroy()
            open.removeAt(open.lastIndex)
            open.last().restart().start().resume()
        }
    }

    @Test fun picturesOfAllKinds() {
        assertEquals(2400 to 1200, decodePicture(paint(3000, 1500, Color.RED), 2400).let { it.width to it.height })
        for (format in listOf(Bitmap.CompressFormat.PNG, Bitmap.CompressFormat.JPEG, Bitmap.CompressFormat.WEBP_LOSSY)) {
            assertEquals(300 to 600, decodePicture(paint(300, 600, Color.RED, format), 2400).let { it.width to it.height })
        }
        for (data in listOf("", "no picture")) assertTrue(runCatching { decodePicture(data.toByteArray(), 100) }.exceptionOrNull() is IOException)
    }

    @Test fun anAgentThatStarts() {
        daemon.start(held = true)
        val sessions = pairByLink()
        until("the agent to start") { sessions.actionBar!!.subtitle == "Starting agy acp…" }
        picture(sessions, "starting")
        daemon.release()
        until("the agent") { sessions.actionBar!!.subtitle.let { it != null && "…" !in it } }

        fun said(ready: Boolean, ran: String?, agent: String?) =
            sessions.connectionProblem(Client.State.Connected(Banner("S", "box", "1", ready, ran, listOf(Banner.Agent("agy", "Antigravity"), Banner.Agent("claude", "Claude")))), agent)
        assertEquals("Restarting agy acp…", said(false, "Antigravity 1", null))
        assertEquals("Restarting agy acp…", said(false, "Antigravity 1", "Antigravity"))
        assertEquals(null, said(false, "Antigravity 1", "Claude")) // has nothing to do with it
        assertEquals(null, said(true, "Antigravity 1", null))
    }

    @Test fun settingsAndWork() {
        daemon.start()
        pairByLink()
        val conversation = start(ConversationActivity::class.java, ConversationActivity.intent(RuntimeEnvironment.getApplication(), daemon.project.path))
        until("the connection") { conversation.actionBar!!.subtitle == "project" }
        shadowOf(conversation).clickMenuItem(1)
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val root = dialog.window!!.decorView
        fun said() = views(root).filterIsInstance<TextView>().joinToString("\n") { it.text }
        until("the settings") { "Gemini Neon" in said() && "High" in said() }
        val accept = dialog.findViewById<Switch>(R.id.accept)
        assertTrue(accept.isChecked)
        shadowOf(Looper.getMainLooper()).idle()
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        File("build/screens").apply { mkdirs() }.resolve("settings.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 90, it) }
        val thoughts = dialog.findViewById<Switch>(R.id.thoughts)
        assertTrue(!thoughts.isChecked)
        type(conversation, "work")
        shows(conversation, "cat a.txt")
        assertTrue("Hmm." !in texts(conversation))
        thoughts.performClick()
        shows(conversation, "Hmm.")
        tap(conversation, "Allow")
        shows(conversation, "All done.")
        accept.performClick()
        until("the switch") { accept.isEnabled && !accept.isChecked }
        dialog.findViewById<Spinner>(R.id.model_list).setSelection(1)
        until("the model") { accept.isEnabled && "Claude" in said() && "Low" in said() }
        assertTrue(!accept.isChecked)
        dialog.dismiss()
        shows(conversation, "Claude · Low")

        shadowOf(conversation).clickMenuItem(1)
        val again = ShadowDialog.getLatestDialog() as AlertDialog
        val all = again.findViewById<Switch>(R.id.accept_all)
        until("the settings again") { all.visibility == View.VISIBLE && all.isEnabled }
        assertTrue(!all.isChecked && again.findViewById<TextView>(R.id.accept_note).text.startsWith("The agent still asks"))
        all.performClick()
        until("the switch for all") { all.isEnabled && all.isChecked && !again.findViewById<Switch>(R.id.accept).isEnabled }
        val decor = again.window!!.decorView
        val whole = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        decor.draw(Canvas(whole))
        File("build/screens/settings-all.png").outputStream().use { whole.compress(Bitmap.CompressFormat.PNG, 90, it) }
        type(conversation, "ask")
        shows(conversation, "\"optionId\": \"yes\"")
        assertEquals(View.GONE, conversation.findViewById<View>(R.id.question).visibility)
        all.performClick()
        until("it to be off") { all.isEnabled && !all.isChecked }
        again.dismiss()

        fun working() = views(conversation.window.decorView).any { it.id == R.id.working }
        assertTrue(!working())
        type(conversation, "wait")
        until("the sign of work") { working() && "Working…" in texts(conversation) && "waiting" in texts(conversation) }
        val list = conversation.findViewById<RecyclerView>(R.id.list)
        until("it in view") { (list.layoutManager as LinearLayoutManager).findLastCompletelyVisibleItemPosition() == list.adapter!!.itemCount - 1 }
        picture(conversation, "working")
        conversation.findViewById<View>(R.id.stop).performClick()
        shows(conversation, "Stopped.")
        until("it to go") { !working() }
        type(conversation, "ask")
        shows(conversation, "Reject")
        assertTrue(!working()) // it waits for us
        tap(conversation, "Allow")
        until("the end") { !working() && conversation.findViewById<View>(R.id.stop).visibility == View.GONE }
    }

    @Test fun anotherAgent() {
        daemon.start()
        val sessions = pairByLink()
        shows(sessions, "No conversations yet")
        for (i in 1..30) File(daemon.home, "prj/many-$i").mkdir()
        val dialog = newConversation(sessions)
        val agents = views(dialog.window!!.decorView).filterIsInstance<RadioButton>()
        assertEquals(listOf("fake" to true, "Claude" to false), agents.map { it.text.toString() to it.isChecked })
        agents[1].performClick()
        val folders = (0 until dialog.listView.count).map { dialog.listView.getItemAtPosition(it).toString() }
        assertEquals(32, folders.size)
        assertEquals("prj", folders[0])
        dialog.listView.run { performItemClick(null, folders.indexOf("project"), 0) }
        shadowOf(Looper.getMainLooper()).idle()
        val conversation = start(ConversationActivity::class.java, follow(sessions))
        type(conversation, "hi")
        shows(conversation, "you said hi")
        shows(conversation, "Session 12%")
        shows(start(SessionsActivity::class.java), "Claude · ")

        // Next time it is the one to begin with, and the folder can be chosen.
        val again = newConversation(sessions)
        assertEquals("project", again.listView.getItemAtPosition(0).toString()) // the last one used
        assertEquals("Claude", views(again.window!!.decorView).filterIsInstance<RadioButton>().single { it.isChecked }.text.toString())
        val decor = again.window!!.decorView
        val whole = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        decor.draw(Canvas(whole))
        File("build/screens/new.png").outputStream().use { whole.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }

    @Test @Config(qualifiers = "+night") fun logoAtNight() {
        val sessions = start(SessionsActivity::class.java)
        assertTrue(sessions.findViewById<android.widget.Toolbar>(R.id.toolbar).logo != null)
        picture(sessions, "unpaired-night")
    }

    /** Of a long one only what is near is read, the screen stays where it is when more comes, and the jump to the end is short. */
    @Test fun longConversation() {
        daemon.start()
        pairByLink()
        val first = start(ConversationActivity::class.java, ConversationActivity.intent(RuntimeEnvironment.getApplication(), daemon.project.path))
        type(first, "hello")
        shows(first, "you said hello")
        val session = first.app.backend.run {
            until("the session") { sessions.value?.firstOrNull()?.title != null }
            sessions.value!!.first()
        }
        first.finish()
        open.removeAt(open.lastIndex).pause().stop().destroy()
        daemon.fill(session.id, 1500)
        val conversation = start(ConversationActivity::class.java, ConversationActivity.intent(RuntimeEnvironment.getApplication(), session))
        val list = conversation.findViewById<RecyclerView>(R.id.list)
        var seen = ""
        until("the end") {
            val text = texts(conversation)
            if ("Fetching from yondd… " in text && seen.isEmpty()) {
                seen = text
                picture(conversation, "fetching")
            }
            "answer 1499" in text
        }
        assertTrue(seen, "%" in seen && "answer" !in seen)
        picture(conversation, "long")
        assertTrue("made ${list.childCount} of ${list.adapter!!.itemCount}", list.adapter!!.itemCount < 1500)
        val rows = list.adapter!!.itemCount
        list.scrollToPosition(20)
        shadowOf(Looper.getMainLooper()).idle()
        val visible = texts(conversation).lines().filter { it.startsWith("answer ") || it.startsWith("question ") }
        until("more") { list.adapter!!.itemCount > rows }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(visible, texts(conversation).lines().filter { it.startsWith("answer ") || it.startsWith("question ") })
        type(conversation, "and")
        shows(conversation, "you said and")
    }

    @Test fun tables() {
        daemon.start()
        pairByLink()
        val conversation = start(ConversationActivity::class.java, ConversationActivity.intent(RuntimeEnvironment.getApplication(), daemon.project.path))
        type(conversation, TABLES)
        fun tables() = views(conversation.window.decorView).filterIsInstance<TableView>().filter { it.height > 0 }
        until("the tables") { tables().size == 2 && conversation.findViewById<View>(R.id.stop).visibility == View.GONE }
        val (wraps, scrolls) = tables().map { it.width to (it.parent as View).run { width - paddingLeft - paddingRight } }
        assertTrue("$wraps", wraps.first <= wraps.second)
        assertTrue("$scrolls", scrolls.first > scrolls.second)
        picture(conversation, "tables")
        // A cell's link can be tapped.
        val table = tables()[1]
        val y = table.height - 30f
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) table.dispatchTouchEvent(MotionEvent.obtain(0, 0, action, 20f, y, 0))
        until("the link") { shadowOf(conversation).nextStartedActivity?.data?.host == "example.org" }
    }

    @Test fun columns() {
        fun fit(wanted: List<Int>, needed: List<Int>, available: Int) = TableView.fit(wanted, needed, limit = 60, available).toList()
        assertEquals(listOf(50, 20), fit(listOf(50, 20), listOf(10, 10), 100))
        assertEquals(listOf(80, 20), fit(listOf(500, 20), listOf(10, 10), 100)) // the narrow one keeps what it needs
        assertEquals(listOf(40, 60), fit(listOf(300, 300), listOf(10, 60), 100))
        assertTrue(fit(List(6) { 300 }, List(6) { 50 }, 100).all { it == 50 }) // has to scroll
    }

    @Test fun icon() {
        val icon = RuntimeEnvironment.getApplication().getDrawable(R.mipmap.ic_launcher)!!
        val bitmap = Bitmap.createBitmap(432, 432, Bitmap.Config.ARGB_8888)
        icon.setBounds(0, 0, 432, 432)
        icon.draw(Canvas(bitmap))
        File("build/screens").apply { mkdirs() }.resolve("icon.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 90, it) }
        assertEquals(0xFFDAFA00.toInt(), bitmap.getPixel(216, 216))
    }

    @Test fun markdown() = showMarkdown("markdown")

    @Test @Config(qualifiers = "+night") fun markdownAtNight() = showMarkdown("markdown-night")

    private fun showMarkdown(name: String) {
        daemon.start()
        pairByLink()
        val intent = ConversationActivity.intent(RuntimeEnvironment.getApplication(), daemon.project.path)
        val conversation = start(ConversationActivity::class.java, intent)
        type(conversation, MARKDOWN)
        until("the table") { views(conversation.window.decorView).any { it is TableView && it.height > 0 } }
        until("the end") { conversation.findViewById<View>(R.id.stop).visibility == View.GONE }
        val list = conversation.findViewById<RecyclerView>(R.id.list)
        until("the end in view") { !list.canScrollVertically(1) }
        picture(conversation, name)
        type(conversation, "wait")
        until("an answer to scroll to") { "waiting" in texts(conversation) && !list.canScrollVertically(1) }
        conversation.findViewById<View>(R.id.stop).performClick()
        shows(conversation, "Stopped.")
    }

    private companion object {
        val TABLES = """look:

| Phase | Wall-Clock Time | Share |
|---|---:|---:|
| Analysis, coding, `fast` builds, targeted repros & stdlib coverage (`13:19:17`–`14:10:21`) | ~51 min | **57%** |
| Fast `nextest` pre-checks & fixing 9 regressions | ~17 min | **19%** |

| File | Regions | Cover | Functions | Executed | Lines | Cover |
|---|---:|---:|---:|---:|---:|---:|
| `crates/taipan-cli/src/main.rs` | 139 (18 missed) | 87.05% | 3 (0 missed) | 100.00% | 74 (12 missed) | 83.78% |
| [the lexer](https://example.org/lexer) | 743 (189 missed) | 74.56% | 38 (9 missed) | 76.32% | 495 (146 missed) | 70.51% |"""
        val MARKDOWN = """


## What I changed

The **retry loop** in `client.kt` gave up *too early*. See [the docs](https://kotlinlang.org/docs/flow.html).
Nothing is lost: `agy` keeps its history, and `a/long/path/that/does/not/fit/on/one/line/Client.kt` is **`bold`**.

1. Wait before each try:
   - first 1 s, which is enough when the phone only switches networks
   - then twice as long
2. Stop after ~~5~~ **8** tries

```kotlin
val wait = minOf(30, 1 shl tries)
delay(wait.seconds) // a long line that does not fit on the screen of a phone
```

| Case | Before | After |
|---|--:|--:|
| Wi-Fi lost | 5 s | 30 s |
| `offline` | 1 s | 2 s |

> Not tested on a phone yet.""".trimEnd()
    }
}
