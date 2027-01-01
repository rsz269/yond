package app.yond.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.updatePaddingRelative
import androidx.recyclerview.widget.RecyclerView
import app.yond.Chat
import app.yond.R
import app.yond.Row
import app.yond.core.Alignment
import app.yond.core.Block

/** Shows a [Chat]'s rows. Whoever uses it tells it what has changed. */
class RowAdapter(private val chat: Chat) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    override fun getItemCount() = chat.rows.size

    override fun getItemViewType(position: Int) = when (val row = chat.rows[position]) {
        is Row.Call -> R.layout.row_call
        is Row.User -> R.layout.row_user
        is Row.Pictures -> R.layout.row_pictures
        is Row.Note -> R.layout.row_text
        is Row.Said -> if (row.block is Block.Code || row.block is Block.Table) R.layout.row_code else R.layout.row_text
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(viewType, parent, false)
        if (viewType == R.layout.row_pictures) return PicturesHolder(view)
        val holder = Holder(view)
        fun row() = holder.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let(chat.rows::getOrNull)
        val views = listOfNotNull(holder.itemView, holder.text, holder.lines).distinct()
        for (view in views) {
            view.setOnLongClickListener { row()?.let { copy(view, it) } != null }
            if (viewType == R.layout.row_call) view.setOnClickListener { (row() as? Row.Call)?.let(chat::toggle) }
        }
        return holder
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val row = chat.rows[position]
        if (holder is PicturesHolder) holder.bind(chat.id, row as Row.Pictures) else (holder as Holder).bind(row, chat.rows.getOrNull(position - 1))
    }

    private fun copy(view: View, row: Row) {
        val text = when (row) {
            is Row.User -> row.text
            is Row.Note -> row.text
            is Row.Call -> (listOf("${row.title} ${row.result}".trimEnd()) + row.lines.map { it.text }).joinToString("\n")
            is Row.Said -> plain(row.block)
            is Row.Pictures -> return
        }
        view.context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, text))
        Toast.makeText(view.context, R.string.copied, Toast.LENGTH_SHORT).show()
    }

    private class PicturesHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val list: LinearLayout = view.findViewById(R.id.pictures)

        fun bind(id: String?, row: Row.Pictures) {
            itemView.scrollTo(0, 0)
            itemView.alpha = if (row.sending) 0.5f else 1f
            list.gravity = if (row.mine) Gravity.END else Gravity.START
            while (list.childCount > row.pictures.size) list.removeViewAt(list.childCount - 1)
            for ((i, picture) in row.pictures.withIndex()) {
                val view = list.getChildAt(i) as Thumbnail? ?: Thumbnail(itemView.context, 140).also(list::addView)
                view.show(id, picture)
                view.setOnClickListener { if (id != null) it.context.startActivity(PictureActivity.intent(it.context, id, picture)) }
            }
        }
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val text: TextView = view.findViewById(R.id.text)
        val lines: TextView? = view.findViewById(R.id.lines)
        private val result: TextView? = view.findViewById(R.id.result)
        private val more: TextView? = view.findViewById(R.id.more)
        private val context = view.context
        private val density = context.resources.displayMetrics.density

        private val regular = context.resources.getFont(R.font.sans)
        private val bold = Typeface.create(regular, Typeface.BOLD)

        private fun color(id: Int) = context.getColor(id)

        fun bind(row: Row, before: Row?) {
            when (row) {
                is Row.User -> {
                    text.text = row.text
                    text.alpha = if (row.sending) 0.5f else 1f
                }
                is Row.Note -> {
                    val aboutCall = row.kind == Row.Note.Kind.ALLOWED || row.kind == Row.Note.Kind.REFUSED
                    text.text = if (aboutCall) oneLine(row.text) else row.text
                    look(15f, if (row.kind == Row.Note.Kind.ALLOWED) R.color.dim else if (row.kind == Row.Note.Kind.ERROR) R.color.removed else R.color.warning, lines = if (aboutCall) 1 else Int.MAX_VALUE)
                    place(0, 12)
                }
                is Row.Call -> bind(row)
                is Row.Said -> bind(row, before)
                is Row.Pictures -> Unit // they have another holder
            }
        }

        private fun bind(row: Row.Call) {
            val title = oneLine(row.title)
            text.text = if (row.details) (if (row.lines.isEmpty()) "▸ " else "▾ ") + title else title
            // The end of a path tells most.
            text.ellipsize = if (row.title.startsWith("Edit ") || row.title.startsWith("Write ")) TextUtils.TruncateAt.MIDDLE else TextUtils.TruncateAt.END
            result!!.text = row.result
            result.visibility = if (row.result.isEmpty()) View.GONE else View.VISIBLE
            text.setTextColor(color(if (row.state == Row.Call.State.FAILED) R.color.removed else if (row.state == Row.Call.State.GOING) R.color.warning else R.color.accent))
            lines!!.visibility = if (row.lines.isEmpty()) View.GONE else View.VISIBLE
            lines.text = styled(context, row.lines)
            more!!.visibility = if (row.hidden > 0) View.VISIBLE else View.GONE
            if (row.hidden > 0) more.text = context.resources.getQuantityString(R.plurals.more_lines, row.hidden, row.hidden)
        }

        private fun bind(row: Row.Said, before: Row?) {
            val block = row.block
            val place = block.place
            val near = before is Row.Said && before.thought == row.thought && place.inList && before.block.place.inList
            place(place.quotes * 12 + place.indent * 7, if (near) 6 else 15)
            val color = if (row.thought || place.quotes > 0) R.color.dim else R.color.text
            when (block) {
                is Block.Paragraph -> {
                    look(if (row.thought) 15f else 17f, color)
                    text.text = styled(context, block.text, place.marker)
                }
                is Block.Heading -> {
                    look(if (block.level == 1) 23f else if (block.level == 2) 20f else 17f, color, bold)
                    text.text = styled(context, block.text, place.marker)
                }
                is Block.Rule -> {
                    look(17f, R.color.dim)
                    text.text = "———"
                }
                is Block.Code -> text.text = block.code
                is Block.Table -> text.text = table(block)
            }
            // Only then, since it takes touches from the list.
            if (itemView === text) text.movementMethod = if (hasLinks(text.text)) LinkMovementMethod.getInstance() else null
        }

        private fun look(size: Float, color: Int, typeface: Typeface = regular, lines: Int = Int.MAX_VALUE) {
            text.setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            text.setTextColor(color(color))
            text.typeface = typeface
            text.maxLines = lines
            text.ellipsize = if (lines == 1) TextUtils.TruncateAt.END else null
        }

        private fun place(indent: Int, above: Int) =
            itemView.updatePaddingRelative(start = ((20 + minOf(indent, 120)) * density).toInt(), top = (above * density).toInt())
    }

    companion object {
        private val BREAK = Regex("\\s*\n\\s*")

        /** As much as could fit in a line. */
        private fun oneLine(text: String) = text.take(300).replace(BREAK, " ")

        fun plain(block: Block): String = when (block) {
            is Block.Paragraph -> block.text.text
            is Block.Heading -> block.text.text
            is Block.Code -> block.code
            is Block.Table -> table(block)
            is Block.Rule -> "---"
        }

        /** In a font in which all characters are as wide. */
        fun table(table: Block.Table): String {
            val widths = table.alignments.indices.map { column -> table.rows.maxOf { it[column].text.length } }
            val rows = table.rows.map { row ->
                row.withIndex().joinToString("  ") { (column, cell) ->
                    val space = widths[column] - cell.text.length
                    when (table.alignments[column]) {
                        Alignment.LEFT -> cell.text + " ".repeat(space)
                        Alignment.CENTER -> " ".repeat(space / 2) + cell.text + " ".repeat(space - space / 2)
                        Alignment.RIGHT -> " ".repeat(space) + cell.text
                    }
                }.trimEnd()
            }
            return (listOf(rows[0], widths.joinToString("  ") { "─".repeat(it) }) + rows.drop(1)).joinToString("\n")
        }
    }
}
