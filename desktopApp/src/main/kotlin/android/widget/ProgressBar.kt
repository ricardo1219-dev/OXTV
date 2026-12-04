package android.widget

import android.content.Context
import android.util.AttributeSet
import android.view.View

open class ProgressBar : View {
    constructor(context: Context) : super(context)
    constructor(context: Context, attributes: AttributeSet?) : super(context, attributes)
    constructor(context: Context, attributes: AttributeSet?, style: Int) : super(context, attributes, style)
}
