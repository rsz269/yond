package app.yond.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import app.yond.R
import app.yond.connection
import app.yond.data.ThreadSource
import app.yond.net.ConnectionState

/** All conversations. */
class ThreadListActivity : Activity() {
    private lateinit var screen: ListScreen
    private val adapter = ThreadListAdapter { startActivity(ThreadActivity.intent(this, it)) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        screen = ListScreen(this, R.string.threads_empty)
        setTitle(R.string.threads_title)
        screen.list.adapter = adapter
    }

    override fun onStart() {
        super.onStart()
        val threads = ThreadSource.threads()
        adapter.submitList(threads)
        screen.showEmpty(threads.isEmpty())
        connection.onStateChanged = ::showConnection
        showConnection(connection.state)
    }

    override fun onStop() {
        super.onStop()
        connection.onStateChanged = null
    }

    private fun showConnection(state: ConnectionState) {
        screen.toolbar.subtitle = when (state) {
            ConnectionState.Starting -> null
            ConnectionState.Unpaired -> getString(R.string.state_unpaired)
            is ConnectionState.Connecting -> getString(R.string.state_connecting, state.label)
            is ConnectionState.Connected -> getString(R.string.state_connected, state.label)
            is ConnectionState.Offline -> getString(R.string.state_offline, state.label, getString(state.failure.message))
        }
        invalidateOptionsMenu()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(Menu.NONE, MENU_PAIR, Menu.NONE, R.string.pair_title)
        menu.add(Menu.NONE, MENU_UNPAIR, Menu.NONE, R.string.unpair)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(MENU_UNPAIR).isVisible = connection.state.label != null
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            MENU_PAIR -> startActivity(Intent(this, PairActivity::class.java))
            MENU_UNPAIR -> confirmUnpair()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun confirmUnpair() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.unpair_title, connection.state.label ?: return))
            .setMessage(R.string.unpair_message)
            .setPositiveButton(R.string.unpair) { _, _ -> connection.unpair() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private val ConnectionState.label: String?
        get() = when (this) {
            ConnectionState.Starting, ConnectionState.Unpaired -> null
            is ConnectionState.Connecting -> label
            is ConnectionState.Connected -> label
            is ConnectionState.Offline -> label
        }

    private companion object {
        const val MENU_PAIR = 1
        const val MENU_UNPAIR = 2
    }
}
