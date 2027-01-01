package app.yond.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import app.yond.R
import app.yond.app
import app.yond.core.ConnectionException
import app.yond.core.Picture
import app.yond.core.RpcException
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One picture, on all of the screen. */
class PictureActivity : Activity() {
    private var loading: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_ID)
        if (id == null || app.backend.server.value == null) return finish()
        WindowCompat.enableEdgeToEdge(window)
        setContentView(R.layout.screen_picture)
        val status = findViewById<TextView>(R.id.status)
        ViewCompat.setOnApplyWindowInsetsListener(status) { view, insets ->
            view.updatePadding(bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom + view.paddingTop)
            insets
        }
        val view = findViewById<ZoomView>(R.id.picture)
        val picture = Picture(intent.getStringExtra(EXTRA_BLOB), intent.getStringExtra(EXTRA_PATH), intent.getStringExtra(EXTRA_OCCASION).orEmpty())
        view.contentDescription = picture.name.ifEmpty { getString(R.string.picture) }
        app.thumbnails[id, picture]?.let(view::show)
        status.setText(R.string.loading)
        loading = app.scope.launch {
            try {
                val data = app.backend.picture(id, picture)
                view.show(withContext(Dispatchers.Default) { decodePicture(data, MAX_SHOWN) })
                status.text = picture.name
                status.visibility = if (picture.name.isEmpty()) View.GONE else View.VISIBLE
            } catch (e: RpcException) {
                status.text = e.message
            } catch (e: ConnectionException) {
                status.setText(reasonText(e.reason))
            } catch (_: IOException) {
                status.setText(R.string.picture_broken)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        loading?.cancel()
    }

    companion object {
        private const val EXTRA_ID = "id"
        private const val EXTRA_BLOB = "blob"
        private const val EXTRA_PATH = "path"
        private const val EXTRA_OCCASION = "occasion"
        private const val MAX_SHOWN = 4_096 // what every phone can draw

        fun intent(context: Context, id: String, picture: Picture): Intent = Intent(context, PictureActivity::class.java)
            .putExtra(EXTRA_ID, id).putExtra(EXTRA_BLOB, picture.blob).putExtra(EXTRA_PATH, picture.path).putExtra(EXTRA_OCCASION, picture.occasion)
    }
}
