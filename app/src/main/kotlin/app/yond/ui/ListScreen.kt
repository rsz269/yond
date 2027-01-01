package app.yond.ui

import android.app.Activity
import android.view.View
import android.widget.TextView
import android.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.yond.R

/** The layout both activities use (screen_list.xml), drawn edge to edge. */
class ListScreen(activity: Activity, emptyText: Int) {
    val toolbar: Toolbar
    val list: RecyclerView
    private val empty: TextView

    init {
        WindowCompat.enableEdgeToEdge(activity.window)
        activity.setContentView(R.layout.screen_list)
        toolbar = activity.findViewById(R.id.toolbar)
        list = activity.findViewById(R.id.list)
        empty = activity.findViewById(R.id.empty)

        empty.setText(emptyText)
        activity.setActionBar(toolbar)

        list.layoutManager = LinearLayoutManager(activity)
        list.setHasFixedSize(true)
        list.itemAnimator = null // no cross-fade on every update while a response streams in

        // The list scrolls behind the navigation bar; everything else stays clear of the system bars.
        ViewCompat.setOnApplyWindowInsetsListener(activity.findViewById(R.id.root)) { root, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            root.updatePadding(left = bars.left, top = bars.top, right = bars.right)
            list.updatePadding(bottom = bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
    }

    fun showEmpty(isEmpty: Boolean) {
        empty.visibility = if (isEmpty) View.VISIBLE else View.GONE
    }
}
