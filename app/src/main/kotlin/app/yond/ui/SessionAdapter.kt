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
import app.yond.core.Session
import app.yond.core.clean
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

class SessionAdapter(private val onOpen: (Session) -> Unit, private val onHold: (Session) -> Unit) : ListAdapter<Session, SessionAdapter.Holder>(Same) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val holder = Holder(LayoutInflater.from(parent.context).inflate(R.layout.row_session, parent, false))
        fun session() = holder.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let(::getItem)
        holder.itemView.setOnClickListener { session()?.let(onOpen) }
        holder.itemView.setOnLongClickListener {
            session()?.let(onHold)
            true
        }
        return holder
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(getItem(position))

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val title: TextView = view.findViewById(R.id.title)
        private val folder: TextView = view.findViewById(R.id.folder)
        private val activity: TextView = view.findViewById(R.id.activity)

        fun bind(session: Session) {
            val context = itemView.context
            title.text = session.title?.let(::clean)?.replace('\n', ' ')?.ifBlank { null } ?: context.getString(R.string.untitled)
            folder.text = session.place
            val shells = if (session.backgroundShells > 0) context.resources.getQuantityString(R.plurals.shells_running, session.backgroundShells, session.backgroundShells) else null
            val status = when {
                session.pendingPermissions > 0 -> R.string.status_asks
                session.running -> R.string.status_running
                session.terminal -> R.string.status_terminal
                else -> null
            }
            val lead = status?.let { "● " + context.getString(it) } ?: shells?.let { "● $it" }
            activity.text = listOfNotNull(lead, if (status != null) shells else null, session.agent?.let(::clean), age(session.updatedAt)).joinToString(" · ")
            activity.setTextColor(
                context.getColor(
                    when {
                        status == R.string.status_asks -> R.color.warning
                        status == R.string.status_running -> R.color.accent
                        status == R.string.status_terminal -> R.color.added
                        shells != null -> R.color.accent
                        else -> R.color.dim
                    },
                ),
            )
        }

        private fun age(time: String): CharSequence? = try {
            val then = OffsetDateTime.parse(time).toInstant().toEpochMilli()
            val now = System.currentTimeMillis()
            if (now - then < DateUtils.MINUTE_IN_MILLIS) itemView.context.getString(R.string.now)
            else DateUtils.getRelativeTimeSpanString(then, now, DateUtils.MINUTE_IN_MILLIS)
        } catch (_: DateTimeParseException) {
            null
        }
    }

    private object Same : DiffUtil.ItemCallback<Session>() {
        override fun areItemsTheSame(old: Session, new: Session) = old.id == new.id
        override fun areContentsTheSame(old: Session, new: Session) = old == new
    }
}
