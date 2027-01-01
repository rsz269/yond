package app.yond.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.util.AttributeSet
import android.view.View

/** Its background comes and goes, while it is on the screen. Only changes the alpha, so nothing is laid out or drawn anew. */
class PulsingDot(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    private val pulse = ObjectAnimator.ofFloat(this, ALPHA, 1f, 0.3f).apply {
        duration = 600
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
    }

    override fun hasOverlappingRendering() = false

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!isVisible) pulse.cancel() else if (!pulse.isStarted) pulse.start()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        pulse.cancel()
    }
}
