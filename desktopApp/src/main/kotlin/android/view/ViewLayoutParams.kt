package android.view

import android.content.Context
import android.util.AttributeSet

// Legacy stubs use this name for several layouts. Preserve their ABI and the
// Android assignability expected by converted bytecode.
open class `View$LayoutParams` : `ViewGroup$LayoutParams` {
    constructor(width: Int, height: Int) : super(width, height)
    constructor(context: Context, attributes: AttributeSet?) : this(WRAP_CONTENT, WRAP_CONTENT)
    constructor(source: `View$LayoutParams`?) : this(source?.width ?: 0, source?.height ?: 0)

    open fun setBaseAttributes(attributes: Any?, widthAttribute: Int, heightAttribute: Int) = Unit

    companion object {
        const val MATCH_PARENT = -1
        const val FILL_PARENT = MATCH_PARENT
        const val WRAP_CONTENT = -2
    }
}

open class `ViewGroup$LayoutParams`(@JvmField var width: Int, @JvmField var height: Int)

open class `ViewGroup$MarginLayoutParams` : `View$LayoutParams` {
    @JvmField var leftMargin = 0
    @JvmField var topMargin = 0
    @JvmField var rightMargin = 0
    @JvmField var bottomMargin = 0
    private var start: Int? = null
    private var end: Int? = null

    constructor(width: Int, height: Int) : super(width, height)
    constructor(context: Context, attributes: AttributeSet?) : super(context, attributes)
    constructor(source: `View$LayoutParams`) : super(source)
    constructor(source: `ViewGroup$LayoutParams`) : super(source.width, source.height)
    constructor(source: `ViewGroup$MarginLayoutParams`) : super(source) {
        setMargins(source.leftMargin, source.topMargin, source.rightMargin, source.bottomMargin)
        start = source.start
        end = source.end
    }

    open fun setMargins(left: Int, top: Int, right: Int, bottom: Int) {
        leftMargin = left
        topMargin = top
        rightMargin = right
        bottomMargin = bottom
    }

    open fun setMarginStart(value: Int) { start = value }
    open fun setMarginEnd(value: Int) { end = value }
    open fun getMarginStart(): Int = start ?: leftMargin
    open fun getMarginEnd(): Int = end ?: rightMargin
    open fun isMarginRelative(): Boolean = start != null || end != null
    open fun resolveLayoutDirection(direction: Int) {
        if (direction == 1) {
            start?.let { rightMargin = it }
            end?.let { leftMargin = it }
        } else {
            start?.let { leftMargin = it }
            end?.let { rightMargin = it }
        }
    }
}
