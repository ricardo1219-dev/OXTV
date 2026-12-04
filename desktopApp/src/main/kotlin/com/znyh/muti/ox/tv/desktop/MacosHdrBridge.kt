package com.znyh.muti.ox.tv.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.awt.LocalAwtWindow
import androidx.compose.ui.geometry.Rect
import com.znyh.muti.ox.tv.playback.VideoOutput
import kotlinx.coroutines.delay
import org.jetbrains.skiko.SkiaLayer
import org.openani.mediamp.mpv.MPVHandle
import java.awt.Component
import java.awt.Container
import kotlin.math.roundToInt

internal object MacosHdrBridge {
    val supported = System.getProperty("os.name").startsWith("Mac") &&
        System.getProperty("os.arch") in listOf("aarch64", "arm64")

    // The pinned MediaMP wrapper uses an opaque registry id, not an mpv_handle pointer.
    private val handleId by lazy { MPVHandle::class.java.getMethod("getPtr\$mediamp_mpv") }

    fun id(handle: MPVHandle): Long = handleId.invoke(handle) as Long

    external fun updateViewport(
        player: Long, window: Long, x: Int, y: Int, width: Int, height: Int, minNits: Float, maxNits: Float,
    ): Boolean
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun NativeHdrPresentation(handle: MPVHandle?, output: VideoOutput, visible: Boolean, bounds: Rect?) {
    val window = LocalAwtWindow.current
    val currentBounds by rememberUpdatedState(bounds)
    val currentOutput by rememberUpdatedState(output)
    LaunchedEffect(handle, output, visible, window) {
        if (!MacosHdrBridge.supported || handle == null || output != VideoOutput.NativeHdr ||
            !visible || window == null) return@LaunchedEffect
        val id = try {
            MacosHdrBridge.id(handle)
        } catch (_: ReflectiveOperationException) {
            return@LaunchedEffect
        }
        var active = false
        try {
            while (true) {
                val gamma = handle.getPropertyString("video-params/gamma")
                val region = currentBounds ?: Rect.Zero
                val windowId = if ((gamma == "pq" || gamma == "hlg") && !region.isEmpty && window.isShowing) {
                    window.findSkiaLayer()?.windowHandle ?: 0L
                } else 0L
                val min = if (windowId != 0L) handle.getPropertyDoubleOrNull("video-params/min-luma") else null
                val max = if (windowId != 0L) handle.getPropertyDoubleOrNull("video-params/max-luma") else null
                val enabled = MacosHdrBridge.updateViewport(
                    id, windowId, region.left.roundToInt(), region.top.roundToInt(),
                    region.width.roundToInt(), region.height.roundToInt(),
                    min?.takeIf { it in 0.0..1.0 }?.toFloat() ?: 0.005f,
                    max?.takeIf { it in 100.0..10_000.0 }?.toFloat() ?: 1000f,
                )
                if (enabled != active) {
                    active = enabled
                    handle.setNativeHdrColor(active, currentOutput)
                }
                delay(250)
            }
        } catch (_: UnsatisfiedLinkError) {
            // The ordinary MediaMP runtime still handles SDR when no patched bridge is bundled.
        } finally {
            if (active) {
                MacosHdrBridge.updateViewport(id, 0L, 0, 0, 0, 0, 0f, 0f)
                handle.setNativeHdrColor(false, currentOutput)
            }
        }
    }
}

private fun MPVHandle.setNativeHdrColor(active: Boolean, output: VideoOutput) {
    val sdr = output != VideoOutput.Auto
    setPropertyString("target-trc", if (active) "pq" else if (sdr) "srgb" else "auto")
    setPropertyString("target-prim", if (active) "bt.2020" else if (sdr) "bt.709" else "auto")
    setPropertyString("tone-mapping", if (active || !sdr) "auto" else "hable")
}

private fun Component.findSkiaLayer(): SkiaLayer? =
    this as? SkiaLayer ?: (this as? Container)?.components?.firstNotNullOfOrNull { it.findSkiaLayer() }
