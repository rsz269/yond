package app.yond.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.widget.TextView
import app.yond.R

/** Text over a bar that fills up. */
class Meter(context: Context, attributes: AttributeSet?) : TextView(context, attributes) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thickness = 3 * resources.displayMetrics.density
    private var percent: Int? = null

    /** Null if it is not known. */
    fun show(label: String, percent: Int?) {
        this.percent = percent
        val new = "$label ${if (percent != null) "$percent%" else "–"}"
        if (new != text.toString()) text = new
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        bar(canvas, 100, R.color.code_border)
        val percent = percent ?: return
        if (percent > 0) bar(canvas, percent.coerceAtMost(100), if (percent >= 95) R.color.removed else if (percent >= 80) R.color.warning else R.color.accent)
    }

    private fun bar(canvas: Canvas, percent: Int, color: Int) {
        paint.color = context.getColor(color)
        val end = maxOf(width * percent / 100f, thickness)
        canvas.drawRoundRect(0f, height - thickness, end, height.toFloat(), thickness / 2, thickness / 2, paint)
    }
}
