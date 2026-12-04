package android.widget

import android.content.Context
import android.util.AttributeSet
import android.view.`View$LayoutParams`
import android.view.`ViewGroup$LayoutParams`
import android.view.`ViewGroup$MarginLayoutParams`

open class `LinearLayout$LayoutParams` : `ViewGroup$MarginLayoutParams` {
    @JvmField var weight = 0f
    @JvmField var gravity = -1

    constructor(width: Int, height: Int) : super(width, height)
    constructor(width: Int, height: Int, weight: Float) : this(width, height) { this.weight = weight }
    constructor(context: Context, attributes: AttributeSet?) : super(context, attributes)
    constructor(source: `View$LayoutParams`) : super(source)
    constructor(source: `ViewGroup$LayoutParams`) : super(source)
    constructor(source: `ViewGroup$MarginLayoutParams`) : super(source)
}

open class `FrameLayout$LayoutParams` : `ViewGroup$MarginLayoutParams` {
    @JvmField var gravity = -1

    constructor(width: Int, height: Int) : super(width, height)
    constructor(width: Int, height: Int, gravity: Int) : this(width, height) { this.gravity = gravity }
    constructor(context: Context, attributes: AttributeSet?) : super(context, attributes)
    constructor(source: `ViewGroup$LayoutParams`) : super(source)
    constructor(source: `ViewGroup$MarginLayoutParams`) : super(source)
}
