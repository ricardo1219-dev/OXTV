package com.znyh.muti.ox.tv.desktop

import org.cef.browser.CefBrowser
import org.cef.browser.CefRendering
import org.cef.handler.CefRenderHandlerAdapter
import org.cef.handler.CefScreenInfo
import org.cef.misc.CefRange
import java.awt.AWTEvent
import java.awt.Color
import java.awt.Cursor
import java.awt.EventQueue
import java.awt.Graphics
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.FocusEvent
import java.awt.event.InputMethodEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.swing.JPanel

internal class ConfigBrowserSurface(
    backgroundColor: Color,
    private val onStartError: (String) -> Unit,
    private val onFirstFrame: () -> Unit,
) : JPanel() {
    private val frameLock = Any()
    private var showFrames = false
    private var page: BufferedImage? = null
    private var popup: BufferedImage? = null
    private var popupBounds: Rectangle? = null
    private var browser: CefBrowser? = null
    private var started = false

    val rendering = CefRendering.CefRenderingWithHandler(object : CefRenderHandlerAdapter() {
        override fun getViewRect(browser: CefBrowser) = Rectangle(0, 0, width.coerceAtLeast(1), height.coerceAtLeast(1))

        override fun getDeviceScaleFactor(browser: CefBrowser): Double = graphicsConfiguration?.defaultTransform?.scaleX ?: 1.0

        override fun getScreenPoint(browser: CefBrowser, viewPoint: Point): Point {
            val origin = if (isShowing) runCatching { locationOnScreen }.getOrNull() else null
            return Point(viewPoint).apply { if (origin != null) translate(origin.x, origin.y) }
        }

        override fun getScreenInfo(browser: CefBrowser, screenInfo: CefScreenInfo): Boolean {
            val screen = graphicsConfiguration ?: return false
            screenInfo.Set(getDeviceScaleFactor(browser), screen.colorModel.pixelSize, 8, false, screen.bounds, screen.bounds)
            return true
        }

        override fun onPopupSize(browser: CefBrowser, bounds: Rectangle) {
            synchronized(frameLock) { popupBounds = Rectangle(bounds) }
        }

        override fun onPopupShow(browser: CefBrowser, show: Boolean) {
            if (!show) {
                synchronized(frameLock) {
                    popup = null
                    popupBounds = null
                }
                repaint()
            }
        }

        override fun onPaint(browser: CefBrowser, popupFrame: Boolean, dirty: Array<Rectangle>, buffer: ByteBuffer, w: Int, h: Int) {
            val first = synchronized(frameLock) {
                if (!showFrames || w <= 0 || h <= 0 || buffer.remaining().toLong() < w.toLong() * h * 4) return
                val previous = if (popupFrame) popup else page
                val image = if (previous != null && previous.width == w && previous.height == h) previous
                    else BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB_PRE)
                // Chromium supplies premultiplied BGRA. Read it as ARGB integers without dropping alpha.
                val pixels = (image.raster.dataBuffer as DataBufferInt).data
                buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(pixels)
                if (popupFrame) popup = image else page = image
                !popupFrame && previous == null
            }
            repaint()
            if (first) EventQueue.invokeLater(onFirstFrame)
        }

        override fun onCursorChange(browser: CefBrowser, type: Int): Boolean {
            EventQueue.invokeLater { cursor = runCatching { Cursor.getPredefinedCursor(type) }.getOrDefault(Cursor.getDefaultCursor()) }
            return true
        }
    }, this)

    init {
        background = backgroundColor
        isFocusable = true
        focusTraversalKeysEnabled = false
        enableInputMethods(true)
        enableEvents(AWTEvent.MOUSE_EVENT_MASK or AWTEvent.MOUSE_MOTION_EVENT_MASK or AWTEvent.MOUSE_WHEEL_EVENT_MASK or
            AWTEvent.KEY_EVENT_MASK or AWTEvent.FOCUS_EVENT_MASK or AWTEvent.INPUT_METHOD_EVENT_MASK)
    }

    fun bind(browser: CefBrowser) {
        this.browser = browser
    }

    fun showLoadedPage() {
        synchronized(frameLock) { showFrames = true }
        browser?.invalidate()
    }

    override fun setBounds(x: Int, y: Int, width: Int, height: Int) {
        val resized = this.width != width || this.height != height
        super.setBounds(x, y, width, height)
        if (resized) updateBrowserSize()
    }

    override fun addNotify() {
        super.addNotify()
        updateBrowserSize()
    }

    private fun updateBrowserSize() {
        val view = browser ?: return
        if (!isDisplayable || width <= 0 || height <= 0) return
        if (!started) {
            started = true
            try {
                view.createImmediately()
            } catch (_: Exception) {
                onStartError("应用内浏览器启动失败")
            } catch (_: LinkageError) {
                onStartError("当前 Desktop 运行时无法加载应用内浏览器")
            }
        } else view.wasResized(width, height)
    }

    override fun paintComponent(graphics: Graphics) {
        super.paintComponent(graphics)
        synchronized(frameLock) {
            page?.let { graphics.drawImage(it, 0, 0, width, height, null) }
            val bounds = popupBounds
            if (bounds != null) popup?.let { graphics.drawImage(it, bounds.x, bounds.y, bounds.width, bounds.height, null) }
        }
    }

    override fun processMouseEvent(event: MouseEvent) {
        if (event.id == MouseEvent.MOUSE_PRESSED) requestFocusInWindow()
        browser?.sendMouseEvent(event)
        super.processMouseEvent(event)
    }

    override fun processMouseMotionEvent(event: MouseEvent) { browser?.sendMouseEvent(event) }
    override fun processMouseWheelEvent(event: MouseWheelEvent) { browser?.sendMouseWheelEvent(event) }
    override fun processKeyEvent(event: KeyEvent) { browser?.sendKeyEvent(event) }

    override fun processFocusEvent(event: FocusEvent) {
        super.processFocusEvent(event)
        browser?.setFocus(event.id == FocusEvent.FOCUS_GAINED)
    }

    override fun processInputMethodEvent(event: InputMethodEvent) {
        val text = event.text ?: return
        val committed = buildString {
            repeat(event.committedCharacterCount) { index -> append(text.setIndex(text.beginIndex + index)) }
        }
        if (committed.isNotEmpty()) browser?.ImeCommitText(committed, CefRange(-1, -1), 0)
        event.consume()
    }
}
