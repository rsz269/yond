package app.yond.ui

import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import app.yond.R
import app.yond.data.ThreadStatus
import app.yond.data.ThreadSummary

class ThreadListAdapter(private val onOpen: (ThreadSummary) -> Unit) :
    ListAdapter<ThreadSummary, ThreadListAdapter.Row>(Diff) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row {
        val row = Row(LayoutInflater.from(parent.context).inflate(R.layout.row_thread, parent, false))
        row.itemView.setOnClickListener {
            val position = row.bindingAdapterPosition
            if (position != RecyclerView.NO_POSITION) onOpen(getItem(position))
        }
        return row
    }

    override fun onBindViewHolder(row: Row, position: Int) = row.bind(getItem(position))

    class Row(view: View) : RecyclerView.ViewHolder(view) {
        private val title: TextView = view.findViewById(R.id.title)
        private val project: TextView = view.findViewById(R.id.project)
        private val activity: TextView = view.findViewById(R.id.activity)

        fun bind(thread: ThreadSummary) {
            title.text = thread.title
            project.text = joined(thread.projectName, thread.branch)
            activity.text = joined(
                statusLabel(thread.status)?.let(itemView.context::getString),
                thread.provider,
                DateUtils.getRelativeTimeSpanString(thread.updatedAt),
            )
        }

        private fun joined(vararg parts: CharSequence?) = parts.filterNotNull().joinToString(" · ")

        private fun statusLabel(status: ThreadStatus): Int? = when (status) {
            ThreadStatus.IDLE -> null
            ThreadStatus.RUNNING -> R.string.status_running
            ThreadStatus.NEEDS_APPROVAL -> R.string.status_needs_approval
            ThreadStatus.NEEDS_INPUT -> R.string.status_needs_input
            ThreadStatus.FAILED -> R.string.status_failed
        }
    }

    private object Diff : DiffUtil.ItemCallback<ThreadSummary>() {
        override fun areItemsTheSame(old: ThreadSummary, new: ThreadSummary) = old.id == new.id
        override fun areContentsTheSame(old: ThreadSummary, new: ThreadSummary) = old == new
    }
}
