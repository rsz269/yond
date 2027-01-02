package app.yond.ui

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import app.yond.R
import app.yond.app
import app.yond.core.Client
import app.yond.core.ConnectionException.Reason
import app.yond.core.Folder
import app.yond.core.Session
import app.yond.core.clean

/** Shows a layout edge to edge, with its toolbar. [list], if given, scrolls behind the navigation bar; all else stays clear of the system's bars. */
fun Activity.show(layout: Int, list: Int = 0) {
    WindowCompat.enableEdgeToEdge(window)
    setContentView(layout)
    val bar = findViewById<View>(R.id.bar)
    val toolbar = findViewById<Toolbar>(R.id.toolbar)
    fun centerVertically(child: View) {
        val lp = child.layoutParams as? Toolbar.LayoutParams ?: return
        lp.gravity = (lp.gravity and Gravity.HORIZONTAL_GRAVITY_MASK) or Gravity.CENTER_VERTICAL
    }
    for (i in 0 until toolbar.childCount) centerVertically(toolbar.getChildAt(i))
    toolbar.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
        override fun onChildViewAdded(parent: View, child: View) = centerVertically(child)
        override fun onChildViewRemoved(parent: View, child: View) = Unit
    })
    setActionBar(toolbar)
    val under = if (list != 0) findViewById<View>(list) else null
    ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { root, insets ->
        val bars = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
        )
        root.updatePadding(bars.left, 0, bars.right, if (under == null) bars.bottom else 0)
        bar.updatePadding(top = bars.top)
        under?.updatePadding(bottom = bars.bottom)
        WindowInsetsCompat.CONSUMED
    }
}

/** Where a conversation is, as seen from the folder that the agent is confined to. That one goes by its own name. */
val Session.place: String get() = Folder(cwd, folder ?: cwd).place
val Folder.place: String get() = clean(name.ifEmpty { cwd.trimEnd('/').substringAfterLast('/') })

/** What to say about the connection; null if all is well. We only hear of the daemon's first agent: others start when needed. */
fun Activity.connectionProblem(state: Client.State?, agent: String? = null): String? = when (state) {
    null, Client.State.Connecting -> getString(R.string.state_connecting, app.backend.server.value?.name.orEmpty())
    is Client.State.Connected -> state.banner.agents.firstOrNull().let { first ->
        if (state.banner.agentReady || (agent != null && first != null && agent != first.name && agent != first.id)) null
        else getString(if (state.banner.agent == null) R.string.agent_starting else R.string.agent_restarting, first?.id ?: "agy")
    }
    is Client.State.Offline -> getString(reasonText(state.reason))
}

fun reasonText(reason: Reason): Int = when (reason) {
    Reason.UNREACHABLE -> R.string.reason_unreachable
    Reason.WRONG_CERTIFICATE -> R.string.reason_certificate
    Reason.NOT_PAIRED -> R.string.reason_not_paired
    Reason.PROTOCOL -> R.string.reason_protocol
}
