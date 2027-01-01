package app.yond.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import app.yond.R
import app.yond.core.Session
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

private val OLD = Duration.ofHours(48)

/** Whether nothing has happened in it for long, and nothing is about to. */
fun Session.isOld(now: Instant): Boolean = !running && pendingPermissions == 0 && !terminal && try {
    OffsetDateTime.parse(updatedAt).toInstant() < now - OLD
} catch (_: DateTimeParseException) {
    false
}

/** The line between newer and older conversations, if there are [count] older ones, which shows and hides them. */
class OlderAdapter(private val onToggle: () -> Unit) : RecyclerView.Adapter<OlderAdapter.Holder>() {
    private var count = 0
    private var open = false

    fun show(count: Int, open: Boolean) {
        if (count == this.count && open == this.open) return
        this.count = count
        this.open = open
        notifyDataSetChanged()
    }

    override fun getItemCount() = if (count > 0) 1 else 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(LayoutInflater.from(parent.context).inflate(R.layout.row_older, parent, false) as TextView).also { it.text.setOnClickListener { onToggle() } }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.text.text = (if (open) "▾ " else "▸ ") + holder.text.resources.getQuantityString(R.plurals.older, count, count)
    }

    class Holder(val text: TextView) : RecyclerView.ViewHolder(text)
}
