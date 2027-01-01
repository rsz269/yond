package app.yond.ui

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import app.yond.R
import app.yond.app
import app.yond.core.ConnectionException
import app.yond.core.NOT_PAIRED
import app.yond.core.PairingLink
import app.yond.core.RpcException
import com.google.mlkit.common.MlKit
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.launch

/** Pairs with a daemon, from a pasted link or one opened from another app. */
class PairActivity : Activity() {
    private lateinit var link: EditText
    private lateinit var button: Button
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        show(R.layout.screen_pair)
        actionBar?.setDisplayHomeAsUpEnabled(true)
        link = findViewById(R.id.link)
        button = findViewById(R.id.pair)
        status = findViewById(R.id.status)
        button.setOnClickListener { pair() }
        findViewById<Button>(R.id.scan).setOnClickListener { scan() }
        if (savedInstanceState == null) intent.dataString?.let(::fill)
    }

    /** With Google's scanner, which needs no permission from us, since it gives us only what it has read. */
    private fun scan() {
        if (!scannerReady) MlKit.initialize(applicationContext)
        scannerReady = true
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).enableAutoZoom().build()
        GmsBarcodeScanning.getClient(this, options).startScan()
            .addOnSuccessListener { it.rawValue?.let(::fill) }
            .addOnFailureListener { status.text = getString(R.string.scan_failed, it.message.orEmpty()) }
    }

    /** Only fills it in: the user still confirms. */
    private fun fill(text: String) {
        link.setText(text)
        status.text = PairingLink.parse(text)?.let { getString(R.string.pair_with, "${it.host}:${it.port}") }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.dataString?.let(::fill)
    }

    private fun pair() {
        val text = link.text.trim()
        val parsed = PairingLink.parse(text.toString())
            ?: return status.setText(if (text.startsWith("yond://pair")) R.string.pair_incomplete else R.string.pair_bad_link)
        button.isEnabled = false
        status.setText(R.string.pair_busy)
        app.scope.launch {
            val problem = try {
                app.backend.pair(parsed, Build.MODEL)
                null
            } catch (e: ConnectionException) {
                getString(reasonText(e.reason))
            } catch (e: RpcException) {
                if (e.code == NOT_PAIRED) getString(R.string.pair_rejected) else e.message
            }
            if (isDestroyed) return@launch
            if (problem == null) {
                // Opened from a link, there may be no list underneath to go back to.
                startActivity(Intent(this@PairActivity, SessionsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
                finish()
            } else {
                button.isEnabled = true
                status.text = problem
            }
        }
    }

    override fun onNavigateUp(): Boolean {
        finish()
        return true
    }

    private companion object {
        var scannerReady = false // once for the whole process
    }
}
