package app.yond.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.text.Spanned
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import android.util.AttributeSet
import android.widget.TextView
import app.yond.R

/** Marks code within a line, which a [ProseView] draws in a box of its own. */
class CodeSpan(private val color: Int) : MetricAffectingSpan() {
    override fun updateMeasureState(paint: TextPaint) { paint.textSize *= 0.93f }
    override fun updateDrawState(paint: TextPaint) {
        paint.textSize *= 0.93f
        paint.color = color
    }
}

/** Text with boxes behind its [CodeSpan]s, one on each line that they take. */
class ProseView(context: Context, attributes: AttributeSet?) : TextView(context, attributes) {
    private val density = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.code) }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.code_border)
        style = Paint.Style.STROKE
        strokeWidth = maxOf(1f, density / 2)
    }

    override fun onDraw(canvas: Canvas) {
        val text = text
        val layout = layout
        if (text is Spanned && layout != null) {
            for (span in text.getSpans(0, text.length, CodeSpan::class.java)) {
                val start = text.getSpanStart(span)
                val end = text.getSpanEnd(span)
                for (line in layout.getLineForOffset(start)..layout.getLineForOffset(end)) {
                    val from = maxOf(start, layout.getLineStart(line))
                    val until = minOf(end, layout.getLineVisibleEnd(line))
                    if (from >= until) continue
                    val a = layout.getPrimaryHorizontal(from)
                    // The position after the last character of a line may be that of the next line's first.
                    val b = if (until == layout.getLineEnd(line) || until == layout.getLineVisibleEnd(line)) layout.getLineRight(line) else layout.getPrimaryHorizontal(until)
                    val x = totalPaddingLeft.toFloat()
                    val baseline = totalPaddingTop + layout.getLineBaseline(line)
                    val top = baseline - textSize * 0.94f
                    val bottom = baseline + textSize * 0.32f
                    canvas.drawRoundRect(x + minOf(a, b), top, x + maxOf(a, b), bottom, 5 * density, 5 * density, fill)
                    canvas.drawRoundRect(x + minOf(a, b), top, x + maxOf(a, b), bottom, 5 * density, 5 * density, border)
                }
            }
        }
        super.onDraw(canvas)
    }
}
