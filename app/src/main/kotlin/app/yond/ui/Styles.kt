package app.yond.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.URLSpan
import android.view.View
import app.yond.Line
import app.yond.R
import app.yond.core.Style
import app.yond.core.Styled

/** With [marker] before it, if it begins a list item. */
fun styled(context: Context, text: Styled, marker: String?): CharSequence {
    if (text.spans.isEmpty() && marker == null) return text.text
    val result = SpannableStringBuilder(if (marker == null) "" else "$marker ")
    val start = result.length
    // A narrow space at both ends of code, for its box.
    val codes = text.spans.filter { it.style == Style.CODE }
    fun moved(index: Int) = start + index + codes.count { it.start < index } + codes.count { it.end <= index }
    var done = 0
    for (code in codes) {
        result.append(text.text, done, code.start).append(NARROW).append(text.text, code.start, code.end).append(NARROW)
        done = code.end
    }
    result.append(text.text, done, text.text.length)
    for (span in text.spans) {
        val look: Any = when (span.style) {
            Style.BOLD -> StyleSpan(Typeface.BOLD)
            Style.ITALIC -> StyleSpan(Typeface.ITALIC)
            Style.CODE -> CodeSpan(context.getColor(R.color.code_text))
            Style.STRIKE -> StrikethroughSpan()
            Style.LINK -> span.url?.takeIf(::opens)?.let(::Link) ?: ForegroundColorSpan(context.getColor(R.color.dim))
        }
        result.setSpan(look, moved(span.start), moved(span.end), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    return result
}

fun styled(context: Context, lines: List<Line>): CharSequence {
    val result = SpannableStringBuilder()
    for ((i, line) in lines.withIndex()) {
        if (i > 0) result.append("\n")
        val start = result.length
        result.append(line.text)
        val color = when (line.kind) {
            Line.Kind.PLAIN -> continue
            Line.Kind.DIM -> R.color.dim
            Line.Kind.ADDED -> R.color.added
            Line.Kind.REMOVED -> R.color.removed
        }
        result.setSpan(ForegroundColorSpan(context.getColor(color)), start, result.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    return result
}

private const val NARROW = '\u202f' // at which no line ends

fun hasLinks(text: CharSequence) = text is Spanned && text.getSpans(0, text.length, URLSpan::class.java).isNotEmpty()

/** Other kinds could do things in other apps. Files are on the daemon's computer. */
private fun opens(url: String) = listOf("https://", "http://", "mailto:").any { url.startsWith(it, ignoreCase = true) }

private class Link(url: String) : URLSpan(url) {
    override fun onClick(view: View) = try {
        super.onClick(view)
    } catch (_: ActivityNotFoundException) {
    }
}
