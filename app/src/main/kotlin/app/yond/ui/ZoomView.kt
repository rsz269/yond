package app.yond.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView
import kotlin.math.max
import kotlin.math.min

/** A picture as large as fits, that two fingers or a double tap enlarge. */
class ZoomView(context: Context, attributes: AttributeSet?) : ImageView(context, attributes) {
    private var bitmap: Bitmap? = null
    private var pictureLeft = 0f // of the picture, in the view
    private var pictureTop = 0f

    /** 1 is as large as fits. */
    var zoom = 1f
        private set

    private val scales = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoom(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }
    })
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent) = true
        override fun onScroll(from: MotionEvent?, to: MotionEvent, dx: Float, dy: Float): Boolean {
            pictureLeft -= dx
            pictureTop -= dy
            place()
            return true
        }
        override fun onDoubleTap(event: MotionEvent): Boolean {
            val bitmap = bitmap ?: return false
            // Enough to fill the width, for long screenshots.
            zoom(if (zoom > 1.01f) 1f else max(3f, width / (bitmap.width * fit(bitmap))), event.x, event.y)
            return true
        }
    })

    init { scaleType = ScaleType.MATRIX }

    /** A better version of the same picture stays where it is. */
    fun show(bitmap: Bitmap) {
        this.bitmap = bitmap
        setImageBitmap(bitmap)
        place()
    }

    private fun fit(bitmap: Bitmap) = min(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height)

    /** Keeps what is at [x], [y] there. */
    fun zoom(wanted: Float, x: Float, y: Float) {
        val now = wanted.coerceIn(1f, MAX_ZOOM)
        pictureLeft = x - (x - pictureLeft) * now / zoom
        pictureTop = y - (y - pictureTop) * now / zoom
        zoom = now
        place()
    }

    private fun place() {
        val bitmap = bitmap ?: return
        if (width == 0 || height == 0) return
        val scale = fit(bitmap) * zoom
        fun within(at: Float, picture: Float, view: Int) = if (picture <= view) (view - picture) / 2 else at.coerceIn(view - picture, 0f)
        pictureLeft = within(pictureLeft, bitmap.width * scale, width)
        pictureTop = within(pictureTop, bitmap.height * scale, height)
        imageMatrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(pictureLeft, pictureTop)
        }
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        place()
    }

    @SuppressLint("ClickableViewAccessibility") // it has no click
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scales.onTouchEvent(event)
        if (!scales.isInProgress) gestures.onTouchEvent(event)
        return true
    }

    private companion object {
        const val MAX_ZOOM = 20f
    }
}
