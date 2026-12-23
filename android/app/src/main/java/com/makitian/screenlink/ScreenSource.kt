package com.makitian.screenlink

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.view.Display
import android.view.Surface
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import kotlin.math.max

/**
 * Feeds the screen into WebRTC. Android 14+ allows one virtual display per permission,
 * so rotation and quality changes resize this one instead of making another.
 */
class ScreenSource(
    context: Context,
    private val projection: MediaProjection,
    private val helper: SurfaceTextureHelper,
    private val observer: CapturerObserver,
    private var quality: Quality,
) : DisplayManager.DisplayListener {
    private val displays = context.getSystemService(DisplayManager::class.java)
    private val density = context.resources.displayMetrics.densityDpi
    private var content: Point? = null
    private var width = 0
    private var height = 0
    private var display: VirtualDisplay? = null
    private var surface: Surface? = null
    @Volatile private var interval = 1_000_000_000L / quality.fps
    private var due = 0L
    @Volatile private var lastSent = 0L

    // A still screen produces no frames, which would leave a new viewer looking at black.
    private val repeat = object : Runnable {
        override fun run() {
            if (System.nanoTime() - lastSent > 150_000_000L) helper.forceFrame()
            helper.handler.postDelayed(this, 100)
        }
    }

    fun start() {
        measure()
        helper.setTextureSize(width, height)
        observer.onCapturerStarted(true)
        helper.startListening { frame ->
            val now = System.nanoTime()
            if (now >= due - 2_000_000L) {
                due = max(due + interval, now)
                lastSent = now
                // Repeated frames keep their old time stamp and would be thrown away, so stamp them here.
                observer.onFrameCaptured(VideoFrame(frame.buffer, frame.rotation, now))
            }
        }
        surface = Surface(helper.surfaceTexture)
        display = projection.createVirtualDisplay(
            "ScreenLink", width, height, density, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null,
        )
        displays.registerDisplayListener(this, null)
        helper.handler.post(repeat)
    }

    fun setQuality(q: Quality) {
        quality = q
        interval = 1_000_000_000L / q.fps
        resize()
    }

    /** Android 14+ reports the size of a single shared app here. */
    fun contentResized(w: Int, h: Int) {
        content = Point(w, h)
        resize()
    }

    private fun resize() {
        val (w, h) = width to height
        measure()
        if (display == null || (w == width && h == height)) return
        helper.setTextureSize(width, height)
        display?.resize(width, height, density)
    }

    @Suppress("DEPRECATION")
    private fun measure() {
        val size = content ?: Point().also { displays.getDisplay(Display.DEFAULT_DISPLAY).getRealSize(it) }
        val scale = minOf(1f, quality.longEdge.toFloat() / max(size.x, size.y))
        // Hardware encoders want multiples of 16.
        width = max(16, (size.x * scale / 16).toInt() * 16)
        height = max(16, (size.y * scale / 16).toInt() * 16)
    }

    override fun onDisplayChanged(id: Int) { if (id == Display.DEFAULT_DISPLAY && content == null) resize() }
    override fun onDisplayAdded(id: Int) {}
    override fun onDisplayRemoved(id: Int) {}

    fun stop() {
        displays.unregisterDisplayListener(this)
        helper.handler.removeCallbacks(repeat)
        helper.stopListening()
        display?.release()
        surface?.release()
        observer.onCapturerStopped()
    }
}
