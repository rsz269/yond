package app.yond.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ClickableSpan
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import app.yond.R
import app.yond.core.Alignment
import app.yond.core.Block
import kotlin.math.ceil

/** Draws a table by itself, which takes much less than a view for each cell. Goes into something that scrolls sideways. */
class TableView(context: Context, attributes: AttributeSet?) : View(context, attributes) {
    private class Cell(val text: CharSequence, val paint: TextPaint, val alignment: Layout.Alignment) {
        /** In one line, and that of its longest word. */
        val width = ceil(Layout.getDesiredWidth(text, paint)).toInt()
        val wordWidth = BREAKS.split(text.toString()).maxOf { ceil(paint.measureText(it)).toInt() }
        var layout: StaticLayout? = null

        fun layOut(width: Int): StaticLayout = layout?.takeIf { it.width == width }
            ?: StaticLayout.Builder.obtain(text, 0, text.length, paint, width).setAlignment(alignment).setLineSpacing(0f, 1.11f).build().also { layout = it }
    }

    private val density = resources.displayMetrics.density
    private val gap = (16 * density).toInt() // between columns
    private val space = (8 * density).toInt() // above and below each row
    private val line = Paint().apply { color = context.getColor(R.color.track) }
    private val thickness = maxOf(1f, density)
    private var rows = emptyList<List<Cell>>()
    private var widths = IntArray(0)
    private var tops = IntArray(0) // of the rows, and the end of the last
    private var touchX = 0f
    private var touchY = 0f

    init {
        setOnClickListener { linkAt(touchX.toInt(), touchY.toInt())?.onClick(this) }
    }

    fun show(table: Block.Table, color: Int) {
        val regular = resources.getFont(R.font.sans)
        fun paint(typeface: Typeface) = TextPaint(Paint.ANTI_ALIAS_FLAG).also {
            it.typeface = typeface
            it.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15f, resources.displayMetrics)
            it.color = color
            it.linkColor = context.getColor(R.color.accent)
            it.density = density
        }
        val head = paint(Typeface.create(regular, Typeface.BOLD))
        val body = paint(regular)
        rows = table.rows.mapIndexed { i, row ->
            row.mapIndexed { column, cell ->
                val alignment = when (table.alignments[column]) {
                    Alignment.LEFT -> Layout.Alignment.ALIGN_NORMAL
                    Alignment.CENTER -> Layout.Alignment.ALIGN_CENTER
                    Alignment.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
                }
                Cell(styled(context, cell, null), if (i == 0) head else body, alignment)
            }
        }
        contentDescription = table.rows.joinToString("\n") { row -> row.joinToString(", ") { it.text } }
        requestLayout()
        invalidate()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        if (rows.isEmpty()) return setMeasuredDimension(0, 0)
        // What scrolls lets us be as wide as we like, but says how much of it can be seen.
        val visible = MeasureSpec.getSize(widthSpec).takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val columns = rows[0].indices
        widths = fit(
            wanted = columns.map { column -> rows.maxOf { it[column].width } },
            needed = columns.map { column -> rows.maxOf { it[column].wordWidth } },
            limit = (160 * density).toInt(),
            available = visible - gap * (columns.last),
        )
        tops = IntArray(rows.size + 1)
        for ((i, row) in rows.withIndex()) tops[i + 1] = tops[i] + row.indices.maxOf { row[it].layOut(widths[it]).height } + 2 * space
        setMeasuredDimension(widths.sum() + gap * columns.last, tops.last())
    }

    override fun onDraw(canvas: Canvas) {
        for ((i, row) in rows.withIndex()) {
            if (i > 0) canvas.drawRect(0f, tops[i].toFloat(), width.toFloat(), tops[i] + thickness * (if (i == 1) 2 else 1), line)
            var x = 0f
            for ((column, cell) in row.withIndex()) {
                canvas.save()
                canvas.translate(x, (tops[i] + space).toFloat())
                cell.layout?.draw(canvas)
                canvas.restore()
                x += widths[column] + gap
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility") // it only remembers where
    override fun onTouchEvent(event: MotionEvent): Boolean {
        touchX = event.x
        touchY = event.y
        return super.onTouchEvent(event)
    }

    private fun linkAt(x: Int, y: Int): ClickableSpan? {
        val row = rows.indices.find { y in tops[it] until tops[it + 1] } ?: return null
        var left = 0
        for ((column, cell) in rows[row].withIndex()) {
            val layout = cell.layout
            if (layout != null && x in left until left + widths[column]) {
                val at = layout.getLineForVertical(y - tops[row] - space)
                val across = (x - left).toFloat()
                if (across < layout.getLineLeft(at) || across > layout.getLineRight(at)) return null
                val offset = layout.getOffsetForHorizontal(at, across)
                return (cell.text as? android.text.Spanned)?.getSpans(offset, offset, ClickableSpan::class.java)?.firstOrNull()
            }
            left += widths[column] + gap
        }
        return null
    }

    companion object {
        private val BREAKS = Regex("[\\s/-]+")

        /**
         * How wide to make the columns. As [wanted] if that fits. Otherwise the wide ones give up what there is too much,
         * but none gets narrower than its longest word [needed], if that is within [limit]. So it can still be too much.
         */
        fun fit(wanted: List<Int>, needed: List<Int>, limit: Int, available: Int): IntArray {
            if (wanted.sum() <= available) return wanted.toIntArray()
            val least = wanted.indices.map { minOf(wanted[it], needed[it], limit) }
            // All may be up to some width, which is the largest at which they fit.
            var low = 0
            var high = wanted.max()
            fun at(width: Int) = wanted.indices.map { minOf(wanted[it], maxOf(width, least[it])) }
            while (low < high) {
                val middle = (low + high + 1) / 2
                if (at(middle).sum() <= available) low = middle else high = middle - 1
            }
            // With so many that they do not fit anyway, they might as well be readable.
            return if (at(low).sum() <= available) at(low).toIntArray() else at(limit * 2 / 3).toIntArray()
        }
    }
}
