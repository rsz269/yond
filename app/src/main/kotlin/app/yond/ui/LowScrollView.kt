package app.yond.ui

import android.content.Context
import android.util.AttributeSet
import android.widget.ScrollView

/** Takes at most a third of the screen's height. */
class LowScrollView(context: Context, attributes: AttributeSet?) : ScrollView(context, attributes) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(resources.displayMetrics.heightPixels / 3, MeasureSpec.AT_MOST))
}
