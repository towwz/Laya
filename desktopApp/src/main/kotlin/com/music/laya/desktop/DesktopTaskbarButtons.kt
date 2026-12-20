package com.music.laya.desktop

import java.awt.BasicStroke
import java.awt.EventQueue
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.Window
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage

/**
 * Previous / Play-Pause / Next under the window's taskbar preview on Windows
 * (`ITaskbarList3::ThumbBarAddButtons`, in `laya_taskbar.dll`).
 *
 * The same contract as [DesktopWindowsMedia]: the player hands it state, it hands back presses.
 * Everything is a no-op off Windows, and when the library is missing or fails to load.
 */
internal object DesktopTaskbarButtons {

    /** What a button does, filled in by the player. */
    internal class Controller(
        val onPrevious: () -> Unit,
        val onPlayPause: () -> Unit,
        val onNext: () -> Unit,
    )

    @Volatile
    private var controller: Controller? = null

    @Volatile
    private var installed = false

    private val available: Boolean by lazy {
        if (!DesktopPlatform.isWindows) return@lazy false
        runCatching { DesktopAnalysisRuntime.loadNative(LIBRARY) }
            .onFailure { DesktopTrackLog.log("taskbar thumbnail buttons unavailable: ${it.message}") }
            .isSuccess
    }

    /** What the buttons do from now on: the player, while it is composed. */
    fun bind(controller: Controller) {
        // Held whether or not the library is there, so what a press does can be checked without Windows.
        this.controller = controller
    }

    /** Presses do nothing until the next [bind]. */
    fun unbind(controller: Controller) {
        if (this.controller === controller) this.controller = null
    }

    /** Puts the buttons on [window]'s preview. Call once the window is on screen with its native handle. */
    fun attach(window: Window) {
        if (!available || installed) return
        val handle = windowHandle(window) ?: run {
            DesktopTrackLog.log("taskbar thumbnail buttons: no native window handle")
            return
        }
        runCatching {
            val size = nativeIconSize(handle).coerceIn(12, 64)
            installed = nativeInstall(
                handle,
                size,
                glyph(size, Glyph.PREVIOUS),
                glyph(size, Glyph.PLAY),
                glyph(size, Glyph.PAUSE),
                glyph(size, Glyph.NEXT),
                DesktopStrings["widget_previous", "Previous"],
                DesktopStrings["play", "Play"],
                DesktopStrings["pause", "Pause"],
                DesktopStrings["widget_next", "Next"],
            )
            if (installed) {
                nativeUpdate(lastPlaying, lastHasTrack)
            } else {
                DesktopTrackLog.log("taskbar thumbnail buttons could not be installed")
            }
        }.onFailure { DesktopTrackLog.log("taskbar thumbnail buttons failed: ${it.message}") }
    }

    /** Stops answering presses; the window is going away. */
    fun detach() {
        if (!installed) return
        installed = false
        runCatching { nativeStop() }
    }

    @Volatile
    private var lastPlaying = false

    @Volatile
    private var lastHasTrack = false

    /** Called on every playback change; the library only redraws when something it shows changed. */
    fun publish(isPlaying: Boolean, hasTrack: Boolean) {
        lastPlaying = isPlaying
        lastHasTrack = hasTrack
        if (!installed) return
        runCatching { nativeUpdate(isPlaying, hasTrack) }
    }

    /**
     * Called from the native side, on the thread that owns the window, when a button is pressed.
     * Handed to the event queue so the window procedure returns at once.
     */
    @JvmStatic
    fun onButton(button: Int) {
        val target = controller ?: return
        val action: () -> Unit = when (button) {
            BUTTON_PREVIOUS -> target.onPrevious
            BUTTON_PLAY_PAUSE -> target.onPlayPause
            BUTTON_NEXT -> target.onNext
            else -> return
        }
        EventQueue.invokeLater { runCatching(action).onFailure { DesktopTrackLog.log("taskbar button failed: ${it.message}") } }
    }

    private fun windowHandle(window: Window): Long? =
        (window as? androidx.compose.ui.awt.ComposeWindow)?.windowHandle?.takeIf { it != 0L }

    internal enum class Glyph { PREVIOUS, PLAY, PAUSE, NEXT }

    /**
     * A white [glyph] on transparent, [size] pixels square, as straight ARGB rows top first — what
     * the library turns into an icon. Antialiased here, which GDI on the native side would not be.
     */
    internal fun glyph(size: Int, glyph: Glyph): IntArray {
        val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            g.color = java.awt.Color.WHITE
            val s = size.toDouble()
            when (glyph) {
                Glyph.PLAY -> g.fill(triangle(s * 0.28, s * 0.18, s * 0.82, s * 0.5, s * 0.28, s * 0.82))
                Glyph.PAUSE -> {
                    val w = s * 0.2
                    val r = s * 0.06
                    g.fill(RoundRectangle2D.Double(s * 0.24, s * 0.2, w, s * 0.6, r, r))
                    g.fill(RoundRectangle2D.Double(s * 0.56, s * 0.2, w, s * 0.6, r, r))
                }
                Glyph.NEXT -> skip(g, s, forward = true)
                Glyph.PREVIOUS -> skip(g, s, forward = false)
            }
        } finally {
            g.dispose()
        }
        return image.getRGB(0, 0, size, size, null, 0, size)
    }

    private fun skip(g: Graphics2D, s: Double, forward: Boolean) {
        // Drawn facing forward, then mirrored for Previous.
        if (!forward) {
            g.translate(s, 0.0)
            g.scale(-1.0, 1.0)
        }
        g.fill(triangle(s * 0.2, s * 0.22, s * 0.66, s * 0.5, s * 0.2, s * 0.78))
        g.stroke = BasicStroke((s * 0.12).toFloat(), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        g.draw(java.awt.geom.Line2D.Double(s * 0.76, s * 0.26, s * 0.76, s * 0.74))
    }

    private fun triangle(x1: Double, y1: Double, x2: Double, y2: Double, x3: Double, y3: Double) =
        Path2D.Double().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
            lineTo(x3, y3)
            closePath()
        }

    @JvmStatic
    private external fun nativeIconSize(handle: Long): Int

    @JvmStatic
    private external fun nativeInstall(
        handle: Long,
        size: Int,
        previous: IntArray,
        play: IntArray,
        pause: IntArray,
        next: IntArray,
        tipPrevious: String,
        tipPlay: String,
        tipPause: String,
        tipNext: String,
    ): Boolean

    @JvmStatic
    private external fun nativeUpdate(isPlaying: Boolean, hasTrack: Boolean)

    @JvmStatic
    private external fun nativeStop()

    private const val LIBRARY = "laya_taskbar"

    // The button ids laya_taskbar_win.cpp uses.
    internal const val BUTTON_PREVIOUS = 0
    internal const val BUTTON_PLAY_PAUSE = 1
    internal const val BUTTON_NEXT = 2
}
