package app.yond.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Outline
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import app.yond.App
import app.yond.R
import app.yond.core.ConnectionException
import app.yond.core.Picture
import app.yond.core.RpcException
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** A small version of a picture, or its name if it cannot be had. As high as it is told, whatever comes. */
class Thumbnail(context: Context, heightDp: Int) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val size = (heightDp * density).toInt()
    private val image = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val name = TextView(context).apply {
        gravity = Gravity.CENTER
        textSize = 13f
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.MIDDLE
        setTextColor(context.getColor(R.color.dim))
        val space = (8 * density).toInt()
        setPadding(space, space, space, space)
    }
    private val app = context.applicationContext as App
    private var id: String? = null
    private var picture: Picture? = null
    private var loading: Job? = null

    /** Whether there is more to see than its name. */
    var isLoaded = false
        private set

    init {
        addView(image, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        addView(name, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        setBackgroundColor(context.getColor(R.color.panel))
        layoutParams = ViewGroup.MarginLayoutParams(size, size).apply { marginEnd = (8 * density).toInt() }
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, 10 * density)
        }
    }

    /** One of the conversation [id]. */
    fun show(id: String?, picture: Picture) {
        if (this.picture == picture && this.id == id && isLoaded) return
        this.id = id
        this.picture = picture
        contentDescription = picture.name.ifEmpty { context.getString(R.string.picture) }
        show(null)
        if (isAttachedToWindow) load() else app.thumbnails[id, picture]?.let(::show)
    }

    private fun show(bitmap: Bitmap?) {
        name.text = ""
        image.setImageBitmap(bitmap)
        isLoaded = bitmap != null
        layoutParams = layoutParams.apply { width = if (bitmap == null) size else (size.toLong() * bitmap.width / bitmap.height).toInt().coerceIn(size / 2, size * 5 / 2) }
    }

    private fun load() {
        loading?.cancel()
        val picture = picture ?: return
        app.thumbnails[id, picture]?.let { return show(it) }
        val id = id ?: return
        loading = app.scope.launch {
            try {
                show(app.thumbnails.load(id, picture))
            } catch (_: RpcException) {
                name.text = context.getString(R.string.picture_gone, contentDescription)
            } catch (_: ConnectionException) { // for good; the screen tells
            } catch (_: IOException) {
                name.text = contentDescription
            }
        }
    }

    // Lists keep views that they do not show, and show them again as they are.
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!isLoaded) load()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        loading?.cancel()
    }
}
