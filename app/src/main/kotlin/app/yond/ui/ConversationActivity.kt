package app.yond.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.format.DateUtils
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.yond.Change
import app.yond.Chat
import app.yond.R
import app.yond.app
import app.yond.core.Limit
import app.yond.core.PendingQuestions
import app.yond.core.Session
import app.yond.core.Step
import app.yond.core.clean
import java.io.IOException
import java.time.Instant
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One conversation. */
class ConversationActivity : Activity(), Chat.Listener {
    private lateinit var chat: Chat
    private lateinit var adapter: RowAdapter
    private val older = SingleAdapter(R.layout.row_reading)
    private val working = SingleAdapter(R.layout.row_working)
    private var settings: SettingsDialog? = null
    private lateinit var list: RecyclerView
    private lateinit var layoutManager: LinearLayoutManager
    private lateinit var input: EditText
    private var watching: Job? = null
    private var asked: String? = null // the request whose question is shown
    private var askCallId: String? = null
    private var askDismissedId: String? = null
    private var askStep = 0
    private val askAnswers = ArrayList<AskAnswer>()

    private class AskAnswer(val selected: MutableList<String> = ArrayList(), var other: String = "")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (app.backend.server.value == null) return finish() // unpaired since
        show(R.layout.screen_conversation)
        actionBar?.setDisplayHomeAsUpEnabled(true)
        val cwd = intent.getStringExtra(EXTRA_CWD).orEmpty()
        chat = lastNonConfigurationInstance as Chat? ?: app.backend.chat(savedInstanceState?.getString(EXTRA_ID) ?: intent.getStringExtra(EXTRA_ID), cwd, intent.getStringExtra(EXTRA_AGENT))

        adapter = RowAdapter(chat)
        list = findViewById(R.id.list)
        layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true } // open at the end
        list.layoutManager = layoutManager
        list.setHasFixedSize(true)
        list.itemAnimator = null // no cross-fade on every change while an answer comes in
        list.adapter = ConcatAdapter(older, adapter, working)
        list.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top < oldBottom - oldTop && following) toEnd() // the keyboard, or a question
        }
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(view: RecyclerView, dx: Int, dy: Int) { // also after the rows have changed
                if (dy != 0) following = !view.canScrollVertically(1)
                if (chat.hasOlder && layoutManager.findFirstVisibleItemPosition() < NEAR) view.post { chat.loadOlder() }
            }
        })

        input = findViewById(R.id.input)
        findViewById<View>(R.id.send).setOnClickListener {
            val text = input.text.toString()
            if (text.isBlank() && chat.attached.isEmpty()) return@setOnClickListener
            input.text.clear()
            following = true
            chat.send(text)
        }
        findViewById<View>(R.id.attach).setOnClickListener { choosePictures() }
        findViewById<View>(R.id.stop).setOnClickListener { chat.stop() }
        findViewById<View>(R.id.terminal_refresh).setOnClickListener {
            following = true
            chat.refresh()
        }
        findViewById<View>(R.id.usage).setOnClickListener { explainUsage() }
        findViewById<View>(R.id.error).setOnClickListener {
            chat.clearError()
            onStatus()
        }
        findViewById<View>(R.id.ask_dismiss).setOnClickListener {
            chat.pendingQuestions?.let { askDismissedId = it.callId }
            showPendingQuestions()
        }
        findViewById<View>(R.id.ask_back).setOnClickListener {
            if (askStep > 0) {
                askAnswers.getOrNull(askStep)?.other = findViewById<EditText>(R.id.ask_other).text.toString()
                askStep--
                showPendingQuestions()
            }
        }
        findViewById<View>(R.id.ask_next).setOnClickListener {
            chat.pendingQuestions?.let(::advanceAsk)
        }
        findViewById<EditText>(R.id.ask_other).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val ans = askAnswers.getOrNull(askStep) ?: return
                ans.other = s?.toString().orEmpty()
                findViewById<View>(R.id.ask_next).isEnabled = ans.selected.isNotEmpty() || ans.other.isNotBlank()
            }
        })
    }

    private var wasTerminal = false

    /** Whether to keep the end in view. */
    private var following = true

    override fun onStart() {
        super.onStart()
        if (isFinishing) return
        adapter.notifyDataSetChanged() // whatever has changed while nobody listened
        chat.listener = this
        watching = app.scope.launch { app.backend.state.collect { onStatus() } }
        onStatus()
    }

    override fun onStop() {
        super.onStop()
        watching?.cancel()
        if (::chat.isInitialized && chat.listener === this) chat.listener = null
    }

    @Deprecated("Deprecated in Java")
    override fun onRetainNonConfigurationInstance(): Any? = if (::chat.isInitialized) chat else null

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        if (::chat.isInitialized) state.putString(EXTRA_ID, chat.id)
    }

    override fun onDestroy() {
        super.onDestroy()
        settings?.dismiss()
        if (::chat.isInitialized && !isChangingConfigurations) chat.release(done = isFinishing)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(Menu.NONE, MENU_SETTINGS, Menu.NONE, R.string.settings).setIcon(R.drawable.settings).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        menu.add(Menu.NONE, MENU_RENAME, Menu.NONE, R.string.rename).setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(MENU_SETTINGS).isVisible = ::chat.isInitialized && !chat.terminal
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            MENU_SETTINGS -> {
                settings?.dismiss()
                settings = SettingsDialog(this, chat)
            }
            MENU_RENAME -> promptRename()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun promptRename() {
        val current = clean(chat.title.orEmpty()).replace('\n', ' ').trim()
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setText(current)
            setSelection(0, current.length)
            setHint(R.string.rename_hint)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.rename_title)
            .setView(input)
            .setPositiveButton(R.string.rename) { _, _ -> input.text.trim().toString().let { if (it.isNotEmpty()) chat.rename(it) } }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onNavigateUp(): Boolean {
        finish()
        return true
    }

    /** With the system's own picker, which needs no permission: we get only what the user chooses. */
    private fun choosePictures() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*").putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, minOf(Chat.MAX_ATTACHED, MediaStore.getPickImagesMaxLimit()))
        } else {
            Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try {
            @Suppress("DEPRECATION") startActivityForResult(intent, CHOOSE_PICTURES)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.no_picker, Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (request != CHOOSE_PICTURES || result != RESULT_OK || data == null || !::chat.isInitialized) return
        val several = data.clipData
        val chosen = if (several != null) (0 until several.itemCount).map { several.getItemAt(it).uri } else listOfNotNull(data.data)
        val (chat, app) = chat to app // which stay, should the phone be turned meanwhile
        app.scope.launch {
            for (uri in chosen.take(Chat.MAX_ATTACHED)) {
                try {
                    val file = withContext(Dispatchers.IO) { app.contentResolver.openInputStream(uri)?.use { it.readBytes() } } ?: throw IOException()
                    chat.attach(app.thumbnails.attach(file))
                } catch (_: IOException) {
                    Toast.makeText(app, R.string.picture_broken, Toast.LENGTH_LONG).show()
                } catch (_: SecurityException) { // it was lent to an earlier run of ours
                    Toast.makeText(app, R.string.picture_broken, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showAttached() {
        val strip = findViewById<View>(R.id.attached_strip)
        val attached = if (chat.terminal) emptyList() else chat.attached
        strip.visibility = if (attached.isEmpty()) View.GONE else View.VISIBLE
        val list = findViewById<LinearLayout>(R.id.attached)
        while (list.childCount > attached.size) list.removeViewAt(list.childCount - 1)
        for ((i, each) in attached.withIndex()) {
            val view = list.getChildAt(i) as Thumbnail? ?: Thumbnail(this, 72).also { it.addView(layoutInflater.inflate(R.layout.remove, it, false)); list.addView(it) }
            view.show(chat.id, each.picture)
            view.contentDescription = getString(R.string.remove_picture)
            view.setOnClickListener { chat.detach(each) }
        }
    }

    override fun onRows(change: Change) {
        val kept = minOf(change.removed, change.inserted)
        if (kept > 0) adapter.notifyItemRangeChanged(change.start, kept)
        if (change.inserted > kept) adapter.notifyItemRangeInserted(change.start + kept, change.inserted - kept)
        if (change.removed > kept) adapter.notifyItemRangeRemoved(change.start + kept, change.removed - kept)
        if (following) toEnd()
    }

    private fun toEnd() {
        // Once the changes are laid out. Jumping to a row that is visible would show its beginning, but scrolling to one
        // that is not would lay out everything between.
        list.post {
            val last = list.adapter!!.itemCount - 1
            if (layoutManager.findLastVisibleItemPosition() < last) layoutManager.scrollToPosition(last) else list.scrollBy(0, Int.MAX_VALUE / 4)
        }
    }

    override fun onStatus() {
        if (chat.isDeleted) return finish()
        val cwd = intent.getStringExtra(EXTRA_CWD).orEmpty()
        title = clean(chat.title ?: intent.getStringExtra(EXTRA_TITLE) ?: getString(R.string.new_session))
        val place = clean(chat.folder?.ifEmpty { null } ?: cwd.trimEnd('/').substringAfterLast('/'))
        val status = connectionProblem(app.backend.state.value, chat.agentName)
            ?: if (chat.question != null) getString(R.string.status_asks) else if (chat.running) getString(R.string.status_running) else null
        val shells = if (chat.backgroundShells > 0) resources.getQuantityString(R.plurals.shells_running, chat.backgroundShells, chat.backgroundShells) else null
        actionBar?.subtitle = listOfNotNull(place.ifEmpty { null }, status, shells).joinToString(" · ")
        findViewById<TextView>(R.id.empty).let {
            it.visibility = if (chat.rows.isEmpty()) View.VISIBLE else View.GONE
            it.text = if (!chat.loading) getString(R.string.conversation_empty) else if (chat.reading) getString(R.string.reading) else fetching()
        }
        findViewById<TextView>(R.id.fetching).showIf(if (chat.rows.isEmpty()) null else if (chat.fetching) fetching() else if (chat.updating) getString(R.string.updating) else null)
        older.shown = chat.hasOlder
        for (id in listOf(R.id.input, R.id.send, R.id.attach)) findViewById<View>(id).visibility = if (chat.terminal) View.GONE else View.VISIBLE
        findViewById<View>(R.id.terminal).visibility = if (chat.terminal) View.VISIBLE else View.GONE
        findViewById<View>(R.id.stop).visibility = if (chat.running) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.error).showIf(chat.error?.let(::clean))
        findViewById<TextView>(R.id.plan).showIf(plan(chat.plan))
        chat.takeReturned()?.let { input.setText(listOf(it, input.text.toString()).filter(String::isNotBlank).joinToString("\n\n")) }
        val isWorking = chat.running && chat.question == null
        if (working.shown != isWorking) {
            working.shown = isWorking
            if (isWorking && following) toEnd()
        }
        if (wasTerminal != chat.terminal) {
            wasTerminal = chat.terminal
            invalidateOptionsMenu()
        }
        settings?.update()
        showAttached()
        showUsage()
        showQuestion()
        showPendingQuestions()
    }

    private fun fetching() = chat.fetched?.let { getString(R.string.fetching_percent, it) } ?: getString(R.string.fetching)
    private fun contextUsed() = chat.context?.let { if (it.used == 0L) 0 else (it.used * 100.0 / it.size).roundToInt().coerceAtLeast(1) }
    private fun limit(kind: Limit.Kind) = chat.limits.find { it.kind == kind }

    private fun showUsage() {
        findViewById<View>(R.id.usage).visibility = if (chat.id != null) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.model).showIf(chat.model?.let(::clean))
        findViewById<Meter>(R.id.usage_context).show(getString(R.string.usage_context), contextUsed())
        findViewById<Meter>(R.id.usage_session).show(getString(R.string.usage_session), limit(Limit.Kind.SESSION)?.let { 100 - it.remaining })
        findViewById<Meter>(R.id.usage_week).show(getString(R.string.usage_week), limit(Limit.Kind.WEEK)?.let { 100 - it.remaining })
    }

    private fun explainUsage() {
        fun describe(title: Int, kind: Limit.Kind): String {
            val limit = limit(kind) ?: return getString(R.string.usage_unknown, getString(title))
            val used = getString(R.string.usage_used, getString(title), 100 - limit.remaining)
            val resets = limit.resetsAt?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: return used
            val flags = DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_ALL
            return used + "\n" + getString(R.string.usage_resets, DateUtils.formatDateTime(this, resets, flags))
        }
        val context = chat.context?.let { getString(R.string.usage_tokens, contextUsed(), it.used, it.size) }
            ?: getString(R.string.usage_unknown, getString(R.string.usage_context))
        AlertDialog.Builder(this)
            .setTitle(chat.model?.let(::clean))
            .setMessage(listOf(context, describe(R.string.usage_session_long, Limit.Kind.SESSION), describe(R.string.usage_week_long, Limit.Kind.WEEK)).joinToString("\n\n"))
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun TextView.showIf(text: String?) {
        if (text != null && text != this.text.toString()) this.text = text
        visibility = if (text != null) View.VISIBLE else View.GONE
    }

    private fun plan(steps: List<Step>): String? {
        val current = steps.firstOrNull { it.status == Step.Status.RUNNING } ?: steps.firstOrNull { it.status == Step.Status.WAITING } ?: return null
        return getString(R.string.plan, steps.indexOf(current) + 1, steps.size, clean(current.title))
    }

    private fun showQuestion() {
        val question = chat.question
        if (question?.requestId == asked) return
        asked = question?.requestId
        val panel = findViewById<View>(R.id.question)
        panel.visibility = if (question != null) View.VISIBLE else View.GONE
        if (question == null) return
        val about = chat.describe(question)
        findViewById<TextView>(R.id.question_title).text = about.title
        findViewById<TextView>(R.id.question_command).showIf(about.command)
        findViewById<TextView>(R.id.question_lines).let {
            it.text = styled(this, about.lines)
            it.visibility = if (about.lines.isEmpty()) View.GONE else View.VISIBLE
        }
        findViewById<ScrollView>(R.id.question_about).scrollTo(0, 0)
        val options = findViewById<LinearLayout>(R.id.question_options)
        options.removeAllViews()
        for (option in question.options) {
            val button = layoutInflater.inflate(R.layout.button_option, options, false) as Button
            button.text = clean(option.name)
            button.filterTouchesWhenObscured = true // another app could cover what it is about
            button.setOnClickListener { chat.answer(question, option) }
            options.addView(button, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun showPendingQuestions() {
        val panel = findViewById<View>(R.id.ask)
        val pending = chat.pendingQuestions
        if (pending == null || pending.callId == askDismissedId) {
            panel.visibility = View.GONE
            return
        }
        if (askCallId != pending.callId) {
            askCallId = pending.callId
            askStep = 0
            askAnswers.clear()
            repeat(pending.questions.size) { askAnswers += AskAnswer() }
        }
        val total = pending.questions.size
        askStep = askStep.coerceIn(0, total - 1)
        val q = pending.questions[askStep]
        val ans = askAnswers[askStep]

        panel.visibility = View.VISIBLE
        findViewById<TextView>(R.id.ask_progress).text = if (total > 1) getString(R.string.question_of, askStep + 1, total) else ""
        findViewById<TextView>(R.id.ask_question).text = clean(q.question)
        findViewById<View>(R.id.ask_hint).visibility = if (q.multiSelect) View.VISIBLE else View.GONE

        val options = findViewById<LinearLayout>(R.id.ask_options)
        options.removeAllViews()
        for (option in q.options) {
            val button = layoutInflater.inflate(R.layout.button_option, options, false) as Button
            val selected = option.label in ans.selected
            val prefix = if (q.multiSelect) (if (selected) "☑ " else "☐ ") else ""
            val desc = option.description?.let { "\n" + clean(it) }.orEmpty()
            button.text = prefix + clean(option.label) + desc
            button.setTextColor(getColor(if (selected) R.color.accent else R.color.text))
            button.setOnClickListener {
                if (q.multiSelect) {
                    if (selected) ans.selected.remove(option.label) else ans.selected.add(option.label)
                    showPendingQuestions()
                } else {
                    ans.selected.clear()
                    ans.selected.add(option.label)
                    ans.other = ""
                    advanceAsk(pending)
                }
            }
            options.addView(button, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        findViewById<ScrollView>(R.id.ask_scroll).scrollTo(0, 0)
        val other = findViewById<EditText>(R.id.ask_other)
        if (other.text.toString() != ans.other) other.setText(ans.other)
        findViewById<View>(R.id.ask_back).visibility = if (askStep > 0) View.VISIBLE else View.GONE
        val next = findViewById<Button>(R.id.ask_next)
        next.setText(if (askStep == total - 1) R.string.send else R.string.question_next)
        next.isEnabled = ans.selected.isNotEmpty() || ans.other.isNotBlank()
    }

    private fun advanceAsk(pending: PendingQuestions) {
        val q = pending.questions[askStep]
        val ans = askAnswers[askStep]
        val other = findViewById<EditText>(R.id.ask_other).text.toString().trim()
        ans.other = other
        if (!q.multiSelect && other.isNotEmpty()) ans.selected.clear()
        if (ans.selected.isEmpty() && other.isEmpty()) return
        if (askStep < pending.questions.lastIndex) {
            askStep++
            showPendingQuestions()
            return
        }
        val reply = pending.questions.mapIndexed { idx, item ->
            val a = askAnswers[idx]
            val chosen = a.selected + listOfNotNull(a.other.trim().ifEmpty { null })
            clean(item.question) + "\n" + chosen.joinToString("\n") { "→ " + clean(it) }
        }.joinToString("\n\n")
        askDismissedId = pending.callId
        findViewById<View>(R.id.ask).visibility = View.GONE
        following = true
        chat.send(reply)
    }

    companion object {
        private const val CHOOSE_PICTURES = 1
        private const val NEAR = 40 // rows from the first, when it is time to read more
        private const val MENU_SETTINGS = 1
        private const val MENU_RENAME = 2
        private const val EXTRA_ID = "id"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_CWD = "cwd"
        private const val EXTRA_AGENT = "agent"

        /** Takes the title along, so that it is right from the first frame. */
        fun intent(context: Context, session: Session): Intent =
            intent(context, session.cwd).putExtra(EXTRA_ID, session.id).putExtra(EXTRA_TITLE, session.title)

        /** For a new one in a folder, with one of the daemon's agents. */
        fun intent(context: Context, cwd: String, agent: String? = null): Intent =
            Intent(context, ConversationActivity::class.java).putExtra(EXTRA_CWD, cwd).putExtra(EXTRA_AGENT, agent)
    }
}
