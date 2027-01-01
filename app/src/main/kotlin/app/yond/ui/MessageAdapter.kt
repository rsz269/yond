package app.yond.ui

import android.graphics.Color
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import app.yond.R
import app.yond.data.Message
import app.yond.data.Role

class MessageAdapter : ListAdapter<Message, MessageAdapter.Row>(Diff) {

    override fun getItemViewType(position: Int) = getItem(position).role.ordinal

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.row_message, parent, false) as TextView
        view.setBackgroundColor(if (viewType == Role.USER.ordinal) parent.context.getColor(R.color.user_message) else Color.TRANSPARENT)
        return Row(view)
    }

    override fun onBindViewHolder(row: Row, position: Int) {
        row.text.text = getItem(position).text
    }

    class Row(val text: TextView) : RecyclerView.ViewHolder(text)

    private object Diff : DiffUtil.ItemCallback<Message>() {
        override fun areItemsTheSame(old: Message, new: Message) = old.id == new.id
        override fun areContentsTheSame(old: Message, new: Message) = old == new
    }
}
