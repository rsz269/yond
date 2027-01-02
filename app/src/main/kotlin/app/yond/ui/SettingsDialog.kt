package app.yond.ui

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import app.yond.Chat
import app.yond.R
import app.yond.app
import app.yond.core.Setting
import app.yond.core.clean

/** The model of a conversation, how much it thinks and whether it shows that, and what it may do without asking. A choice counts at once. */
class SettingsDialog(activity: Activity, private val chat: Chat) {
    private val view: View = activity.layoutInflater.inflate(R.layout.dialog_settings, null)
    private val dialog = AlertDialog.Builder(activity).setTitle(R.string.settings).setView(view).setPositiveButton(R.string.done, null).show()
    private val accept: Switch = view.findViewById(R.id.accept)
    private val acceptAll: Switch = view.findViewById(R.id.accept_all)
    private val coalesce: Switch = view.findViewById(R.id.coalesce)

    init {
        for ((id, kind) in LISTS) view.findViewById<Spinner>(id).onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, item: View?, position: Int, row: Long) {
                val now = find(kind) ?: return
                val chosen = now.choices.getOrNull(position)?.value ?: return
                if (chosen != now.value) chat.choose(now.id, chosen) // or it is only us who show it
            }
            override fun onNothingSelected(parent: AdapterView<*>) = Unit
        }
        accept.setOnClickListener {
            val mode = find(Setting.Kind.MODE)
            val value = if (accept.isChecked) mode?.accepting else ASK
            if (mode != null && value != null) chat.choose(mode.id, value)
        }
        acceptAll.setOnClickListener { chat.choose(ALL, if (acceptAll.isChecked) "on" else "off") }
        coalesce.setOnClickListener { chat.choose(COALESCE, if (coalesce.isChecked) "on" else "off") }
        view.findViewById<Switch>(R.id.thoughts).run { // of the app, not of the conversation
            isChecked = activity.app.backend.showThoughts
            setOnClickListener { activity.app.backend.showThoughts = isChecked }
        }
        chat.clearError()
        chat.loadSettings()
        update()
    }

    private fun find(kind: Setting.Kind): Setting? = chat.settings?.find { it.kind == kind }

    /** Its value for edits without asking, if it has one. */
    private val Setting.accepting: String? get() = choices.find { it.value in ACCEPT }?.value

    /** For when something about the conversation has changed. */
    fun update() {
        if (!dialog.isShowing) return
        val enabled = !chat.choosing && !chat.terminal
        for ((id, kind) in LISTS) {
            val setting = find(kind)?.takeIf { it.choices.isNotEmpty() }
            val list = view.findViewById<Spinner>(id)
            (list.parent as ViewGroup).visibility = if (setting != null) View.VISIBLE else View.GONE
            if (setting == null) continue
            val names = setting.choices.map { clean(it.name) }
            @Suppress("UNCHECKED_CAST") val shown = (list.adapter as ArrayAdapter<String>?)?.let { adapter -> (0 until adapter.count).map(adapter::getItem) }
            if (shown != names) list.adapter = ArrayAdapter(view.context, android.R.layout.simple_spinner_item, names)
                .apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            val position = setting.choices.indexOfFirst { it.value == setting.value }
            if (position >= 0 && list.selectedItemPosition != position) list.setSelection(position)
            list.isEnabled = enabled
        }
        val mode = find(Setting.Kind.MODE)?.takeIf { it.accepting != null }
        val all = chat.settings?.find { it.id == ALL }
        val allOn = all?.value == "on"
        accept.visibility = if (mode != null) View.VISIBLE else View.GONE
        accept.isChecked = (mode != null && mode.value == mode.accepting) || allOn
        accept.isEnabled = enabled && !allOn // edits are among them
        acceptAll.visibility = if (all != null) View.VISIBLE else View.GONE
        acceptAll.isChecked = allOn
        acceptAll.isEnabled = enabled
        val coal = chat.settings?.find { it.id == COALESCE }
        coalesce.visibility = if (coal != null) View.VISIBLE else View.GONE
        coalesce.isChecked = coal?.value != "off"
        coalesce.isEnabled = enabled
        view.findViewById<TextView>(R.id.accept_note).let {
            it.visibility = if (mode != null || all != null) View.VISIBLE else View.GONE
            it.setText(if (allOn) R.string.setting_accept_all_note else R.string.setting_accept_note)
            it.setTextColor(view.context.getColor(if (allOn) R.color.warning else R.color.dim))
        }
        view.findViewById<TextView>(R.id.settings_status).let {
            val text = chat.error?.let(::clean) ?: if (chat.settings == null) view.context.getString(R.string.loading) else null
            it.text = text
            it.visibility = if (text != null) View.VISIBLE else View.GONE
        }
    }

    fun dismiss() = dialog.dismiss()

    private companion object {
        val LISTS = listOf(R.id.model_list to Setting.Kind.MODEL, R.id.thinking_list to Setting.Kind.THINKING)
        const val ALL = "_yond/accept_all" // yondd's own
        const val COALESCE = "_yond/coalesce" // yondd's own
        val ACCEPT = setOf("accept-edits", "acceptEdits") // agy's and Claude's
        const val ASK = "default"
    }
}
