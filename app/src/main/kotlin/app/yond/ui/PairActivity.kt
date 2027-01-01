package app.yond.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import app.yond.R
import app.yond.connection
import app.yond.net.Failure
import app.yond.net.PairingLink

/** Pairs with a server, from a pasted link or one opened from another app. */
class PairActivity : Activity() {
    private lateinit var link: EditText
    private lateinit var button: Button
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.enableEdgeToEdge(window)
        setContentView(R.layout.screen_pair)
        setActionBar(findViewById(R.id.toolbar))
        actionBar?.setDisplayHomeAsUpEnabled(true)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { root, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
            )
            root.updatePadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        link = findViewById(R.id.link)
        button = findViewById(R.id.pair)
        status = findViewById(R.id.status)
        button.setOnClickListener { pair() }
        if (savedInstanceState == null) intent.dataString?.let(link::setText)
    }

    private fun pair() {
        val parsed = PairingLink.parse(link.text.toString()) ?: return status.setText(Failure.BAD_LINK.message)
        button.isEnabled = false
        status.setText(R.string.pair_busy)
        connection.pair(parsed) { failure ->
            if (isDestroyed) return@pair
            if (failure == null) {
                // Opened from a link, there may be no list underneath to go back to.
                startActivity(Intent(this, ThreadListActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
                finish()
            } else {
                button.isEnabled = true
                status.setText(failure.message)
            }
        }
    }

    override fun onNavigateUp(): Boolean {
        finish()
        return true
    }
}
