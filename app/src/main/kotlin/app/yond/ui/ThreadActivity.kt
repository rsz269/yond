package app.yond.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.recyclerview.widget.LinearLayoutManager
import app.yond.R
import app.yond.data.ThreadSource
import app.yond.data.ThreadSummary

/** One conversation. */
class ThreadActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val screen = ListScreen(this, R.string.thread_empty)
        title = intent.getStringExtra(EXTRA_TITLE)
        screen.toolbar.subtitle = intent.getStringExtra(EXTRA_PROJECT)
        actionBar?.setDisplayHomeAsUpEnabled(true)

        val adapter = MessageAdapter()
        (screen.list.layoutManager as LinearLayoutManager).stackFromEnd = true // open at the newest message
        screen.list.adapter = adapter

        val messages = ThreadSource.messages(intent.getStringExtra(EXTRA_ID).orEmpty())
        adapter.submitList(messages)
        screen.showEmpty(messages.isEmpty())
    }

    override fun onNavigateUp(): Boolean {
        finish()
        return true
    }

    companion object {
        private const val EXTRA_ID = "id"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_PROJECT = "project"

        /** Carries the title along, so the toolbar is right on the first frame. */
        fun intent(context: Context, thread: ThreadSummary): Intent =
            Intent(context, ThreadActivity::class.java)
                .putExtra(EXTRA_ID, thread.id)
                .putExtra(EXTRA_TITLE, thread.title)
                .putExtra(EXTRA_PROJECT, thread.projectName)
    }
}
