package app.yond.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import app.yond.R
import app.yond.app
import app.yond.core.Client
import app.yond.core.ConnectionException
import app.yond.core.Folder
import app.yond.core.RpcException
import app.yond.core.Session
import app.yond.core.clean
import java.time.Instant
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** All conversations. */
class SessionsActivity : Activity() {
    private val backend get() = app.backend
    private val recent = SessionAdapter(::open, ::sessionActions)
    private val older = SessionAdapter(::open, ::sessionActions)
    private val between = OlderAdapter {
        showOlder = !showOlder
        showSessions()
    }
    private var showOlder = false
    private val refresher: SwipeRefreshLayout get() = findViewById(R.id.refresh)
    private var watching: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        show(R.layout.screen_sessions, list = R.id.list)
        setTitle(R.string.sessions_title)
        findViewById<RecyclerView>(R.id.list).let {
            it.layoutManager = LinearLayoutManager(this)
            it.setHasFixedSize(true)
            it.itemAnimator = null
            it.adapter = ConcatAdapter(recent, between, older)
        }
        showOlder = savedInstanceState?.getBoolean(SHOW_OLDER) == true
        findViewById<View>(R.id.pair).setOnClickListener { openPairing() }
        refresher.setColorSchemeResources(R.color.accent)
        refresher.setProgressBackgroundColorSchemeResource(R.color.panel)
        refresher.setOnRefreshListener { refresh() }
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putBoolean(SHOW_OLDER, showOlder)
    }

    private fun open(session: Session) = startActivity(ConversationActivity.intent(this, session))

    private fun showSessions() {
        val now = Instant.now()
        val (old, new) = backend.sessions.value.orEmpty().partition { it.isOld(now) }
        recent.submitList(new)
        between.show(old.size, showOlder)
        older.submitList(if (showOlder) old else emptyList())
    }

    private fun refresh() {
        app.scope.launch {
            try {
                backend.refresh()
            } catch (e: ConnectionException) {
                Toast.makeText(applicationContext, reasonText(e.reason), Toast.LENGTH_SHORT).show()
            } finally {
                refresher.isRefreshing = false
            }
        }
    }

    override fun onStart() {
        super.onStart()
        watching = app.scope.launch {
            combine(backend.server, backend.state, backend.sessions) { server, state, sessions -> Triple(server, state, sessions) }
                .collect { (server, state, sessions) ->
                    actionBar?.subtitle = if (server == null) null else connectionProblem(state) ?: server.name
                    showSessions()
                    val empty = findViewById<TextView>(R.id.empty)
                    empty.setText(if (server == null) R.string.not_paired else if (sessions == null) R.string.loading else R.string.sessions_empty)
                    empty.visibility = if (sessions.isNullOrEmpty()) View.VISIBLE else View.GONE
                    refresher.isEnabled = server != null
                    findViewById<View>(R.id.pair).visibility = if (server == null) View.VISIBLE else View.GONE
                    invalidateOptionsMenu()
                }
        }
        for (adapter in listOf(recent, older)) adapter.notifyDataSetChanged() // the times have changed
    }

    override fun onStop() {
        super.onStop()
        watching?.cancel()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(Menu.NONE, MENU_NEW, Menu.NONE, R.string.new_session).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        menu.add(Menu.NONE, MENU_PAIR, Menu.NONE, R.string.pair_title)
        menu.add(Menu.NONE, MENU_UNPAIR, Menu.NONE, R.string.unpair)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val paired = backend.server.value != null
        menu.findItem(MENU_NEW).isVisible = paired
        menu.findItem(MENU_UNPAIR).isVisible = paired
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            MENU_NEW -> chooseFolder()
            MENU_PAIR -> openPairing()
            MENU_UNPAIR -> confirmUnpair()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun openPairing() = startActivity(Intent(this, PairActivity::class.java))

    private var choosing: Job? = null

    /** For a new conversation. */
    private fun chooseFolder() {
        if (choosing?.isActive == true) return
        choosing = app.scope.launch {
            val folders = backend.folders()
            if (!isFinishing && !isDestroyed) choose(folders)
        }
    }

    private fun choose(folders: List<Folder>) {
        if (folders.isEmpty()) return enterFolder("", AgentChoice())
        val agent = AgentChoice()
        AlertDialog.Builder(this)
            .setCustomTitle(agent.view)
            .setItems(folders.map { it.place }.toTypedArray()) { _, which -> begin(folders[which].cwd, agent.chosen) }
            .setNeutralButton(R.string.folder_other) { _, _ -> enterFolder(folders[0].name, AgentChoice(agent.chosen)) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun enterFolder(suggestion: String, agent: AgentChoice) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(suggestion)
            setSelection(suggestion.length)
            setHint(R.string.folder_hint)
        }
        AlertDialog.Builder(this)
            .setCustomTitle(agent.view)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ -> input.text.trim().toString().let { if (it.isNotEmpty()) begin(it, agent.chosen) } }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun begin(folder: String, agent: String?) = startActivity(ConversationActivity.intent(this, folder, agent))

    /** The title of the dialogs for a new conversation, with the agents to choose from if there are several. */
    private inner class AgentChoice(first: String? = null) {
        private val agents = (backend.state.value as? Client.State.Connected)?.banner?.agents.orEmpty()
        val view: View = layoutInflater.inflate(R.layout.title_new, null)
        private val group: RadioGroup = view.findViewById(R.id.agents)
        val chosen: String? get() = agents.getOrNull(group.checkedRadioButtonId)?.id

        init {
            if (agents.size > 1) {
                group.visibility = View.VISIBLE
                agents.forEachIndexed { i, agent ->
                    val button = layoutInflater.inflate(R.layout.button_agent, group, false) as RadioButton
                    button.id = i
                    button.text = clean(agent.name)
                    group.addView(button)
                }
                val last = backend.sessions.value.orEmpty().firstOrNull()?.agent // the one in use, most likely
                group.check(agents.indexOfFirst { if (first != null) it.id == first else it.name == last }.coerceAtLeast(0))
            }
        }
    }

    private fun sessionActions(session: Session) {
        val actions = arrayOf(getString(R.string.rename), getString(R.string.delete))
        AlertDialog.Builder(this)
            .setTitle(clean(session.title.orEmpty()).ifBlank { session.place })
            .setItems(actions) { _, which -> if (which == 0) promptRename(session) else confirmDelete(session) }
            .show()
    }

    private fun promptRename(session: Session) {
        val current = clean(session.title.orEmpty()).replace('\n', ' ').trim()
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setText(current)
            setSelection(0, current.length)
            setHint(R.string.rename_hint)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.rename_title)
            .setView(input)
            .setPositiveButton(R.string.rename) { _, _ -> input.text.trim().toString().let { if (it.isNotEmpty()) rename(session, it) } }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun rename(session: Session, title: String) {
        app.scope.launch {
            val problem = try {
                return@launch backend.rename(session.id, title)
            } catch (e: ConnectionException) {
                getString(reasonText(e.reason))
            } catch (e: RpcException) {
                e.message
            }
            Toast.makeText(applicationContext, problem, Toast.LENGTH_LONG).show()
        }
    }

    private fun confirmDelete(session: Session) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.delete_title, session.title ?: session.place))
            .setMessage(R.string.delete_message)
            .setPositiveButton(R.string.delete) { _, _ -> delete(session) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun delete(session: Session) {
        app.scope.launch {
            val problem = try {
                return@launch backend.delete(session.id)
            } catch (e: ConnectionException) {
                getString(reasonText(e.reason))
            } catch (e: RpcException) {
                e.message
            }
            Toast.makeText(applicationContext, problem, Toast.LENGTH_LONG).show()
        }
    }

    private fun confirmUnpair() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.unpair_title, backend.server.value?.name ?: return))
            .setMessage(R.string.unpair_message)
            .setPositiveButton(R.string.unpair) { _, _ -> backend.unpair() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private companion object {
        const val MENU_NEW = 1
        const val MENU_PAIR = 2
        const val MENU_UNPAIR = 3
        const val SHOW_OLDER = "older"
    }
}
