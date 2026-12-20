package com.music.laya.desktop

import java.awt.Component
import java.awt.Container
import java.awt.EventQueue
import java.awt.Frame
import java.awt.Window
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.lang.ref.WeakReference
import javax.swing.Timer
import kotlin.concurrent.thread
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.skia.Surface
import org.jetbrains.skiko.SkiaLayer

/**
 * Hands memory back while the main window is minimized or hidden in the tray, and takes it again on show.
 *
 * A started Laya holds ~780 MB private on Windows, and little of it is the Java heap: ~177 MB is the GPU driver's
 * write-combined heaps behind the window's Direct3D device, and decoded artwork sits in native memory. None of it is
 * needed while nothing is on screen, so a short while after the window goes away:
 *
 * 1. The window's Direct3D renderer is disposed — device, swap chain, Skia's GPU context and every texture with
 *    them — and nothing draws at all. The window, its handle (which the native frame, SMTC and the taskbar
 *    buttons hang off) and the whole composition stay; only skiko's redrawer goes, and on show a new one is
 *    made exactly as at start-up. Windows only: it is where the memory is, and where it was tried.
 * 2. Compose then has no frames. A hidden window already stops recomposing (see the mini player), so effects
 *    keyed on playback — SMTC, scrobbling, the taskbar buttons — went stale in the tray. While released, the
 *    scene is stepped once a second into a 1×1 CPU surface instead: effects and state stay current, animations
 *    advance at a crawl, and no GPU is involved.
 * 3. Decoded artwork and signature images are dropped from their in-memory caches (the disk caches stay).
 * 4. The garbage collector runs off the event thread, so Skia's native bitmaps are freed and G1 can return the
 *    heap to Windows. `-XX:+ExplicitGCInvokesConcurrent` (see build.gradle.kts) keeps that a concurrent cycle:
 *    audio is decoded and written on its own threads and never waits for it.
 *
 * Skiko has no public switch for 1: its `SkiaLayer.dispose()` is final (and a disposed layer throws on every
 * later invalidation), so the redrawer is swapped through skiko's own `RedrawerManager`, found reflectively. If
 * skiko's internals ever stop matching, this falls back to steps 3–4 alone and logs why once.
 */
internal object DesktopBackgroundMemory {

    /** How long the window must stay away before anything is released: a quick minimize-restore costs nothing. */
    private const val RELEASE_DELAY_MS = 1_500

    /** How often the released scene is stepped. */
    private const val STEP_INTERVAL_MS = 1_000

    private val _released = MutableStateFlow(false)

    /** Whether the window's memory is handed back right now. */
    val released: StateFlow<Boolean> = _released

    private var windowRef: WeakReference<Window>? = null

    /** The layer whose renderer was disposed, while it is. */
    private var releasedLayer: SkiaLayer? = null

    private var surface: Surface? = null

    private val releaseTimer = Timer(RELEASE_DELAY_MS) { release() }.apply { isRepeats = false }

    private val stepTimer = Timer(STEP_INTERVAL_MS) { step() }.apply { isRepeats = true }

    @Volatile
    private var stepFailures = 0

    /** Watches [window]. Called once, on the event thread, when the window first shows. */
    fun install(window: Window) {
        if (windowRef?.get() === window) return
        windowRef = WeakReference(window)
        window.addWindowListener(object : WindowAdapter() {
            override fun windowIconified(e: WindowEvent) = onAway()
            override fun windowDeiconified(e: WindowEvent) = onBack()
        })
        window.addWindowStateListener { if (isAway(window)) onAway() else onBack() }
        window.addComponentListener(object : ComponentAdapter() {
            override fun componentHidden(e: ComponentEvent) = onAway()
            override fun componentShown(e: ComponentEvent) = onBack()
        })
    }

    /**
     * Puts everything back before the window is shown again. [DesktopWindowVisibility.show] calls this first, so
     * the window never appears without a renderer; the listeners above catch every other way back.
     */
    fun restore() {
        if (!EventQueue.isDispatchThread()) {
            EventQueue.invokeLater(::restore)
            return
        }
        releaseTimer.stop()
        if (!_released.value) return
        stepTimer.stop()
        releasedLayer?.let { layer ->
            if (SkikoInternals.recreateRenderer(layer)) {
                layer.needRender()
            } else {
                DesktopTrackLog.log("background memory: could not recreate the window renderer")
            }
        }
        releasedLayer = null
        surface?.close()
        surface = null
        _released.value = false
        DesktopTrackLog.log("background memory: window back, renderer restored")
    }

    private fun isAway(window: Window): Boolean =
        !window.isShowing || ((window as? Frame)?.extendedState?.and(Frame.ICONIFIED) ?: 0) != 0

    private fun onAway() {
        val window = windowRef?.get() ?: return
        if (!isAway(window) || _released.value) return
        releaseTimer.restart()
    }

    private fun onBack() {
        val window = windowRef?.get() ?: return
        if (isAway(window)) return
        restore()
    }

    private fun release() {
        val window = windowRef?.get() ?: return
        if (!isAway(window) || _released.value) return
        _released.value = true
        val minimized = window.isShowing

        // 1–2: the renderer, where it is safe to drop.
        if (DesktopPlatform.isWindows) {
            val layer = findSkiaLayer(window)
            // A minimized window still owes its effects their frames, so only drop the renderer if the scene can be stepped.
            val canStep = SkikoInternals.canStep()
            if (layer != null && (canStep || !minimized) && SkikoInternals.disposeRenderer(layer)) {
                releasedLayer = layer
                if (canStep) stepTimer.restart()
            }
        }

        // 3: decoded images. What is on screen stays referenced by its composable and survives.
        runCatching { DesktopArtworkCache.clear() }
        runCatching { DesktopSignatureImages.clearMemory() }

        DesktopTrackLog.log(
            "background memory: window ${if (minimized) "minimized" else "hidden"}; " +
                if (releasedLayer != null) "renderer released" else "caches trimmed",
        )

        // 4: off the event thread, so the window's own events never wait for it.
        thread(name = "laya-background-gc", isDaemon = true, priority = Thread.MIN_PRIORITY) {
            System.gc()
        }
    }

    /** One step of the released scene: recomposition, effects and a draw nobody sees, into a 1×1 raster. */
    private fun step() {
        val layer = releasedLayer ?: return stepTimer.stop()
        val delegate = layer.renderDelegate ?: return
        val nanoTime = SkikoInternals.frameTime() ?: return stepTimer.stop()
        runCatching {
            val target = surface ?: Surface.makeRasterN32Premul(1, 1).also { surface = it }
            delegate.onRender(target.canvas, 1, 1, nanoTime)
        }.onFailure {
            // A failure every second would fill the log; three in a row and the stepping stops.
            if (++stepFailures >= 3) {
                stepTimer.stop()
                DesktopTrackLog.log("background memory: stepping the hidden scene failed, stopped: ${it.message}")
            }
        }.onSuccess { stepFailures = 0 }
    }

    /** Whether this skiko still has what [release] needs: the renderer swap, and the clock to step the scene on. */
    internal fun skikoSupport(): Pair<Boolean, Boolean> = SkikoInternals.disposable to SkikoInternals.canStep()

    private fun findSkiaLayer(component: Component): SkiaLayer? = when (component) {
        is SkiaLayer -> component
        is Container -> component.components.firstNotNullOfOrNull(::findSkiaLayer)
        else -> null
    }

    /**
     * The parts of skiko 0.9.x this needs and does not expose: `SkiaLayer.redrawerManager`, its
     * `findNextWorkingRenderApi(recreation)` and `dispose()`, `Redrawer.dispose()` and the frame clock's origin in
     * `RedrawerKt.initialTime`. Each is looked up once and checked; a mismatch disables only what needs it.
     */
    private object SkikoInternals {

        private val managerField = runCatching {
            SkiaLayer::class.java.getDeclaredField("redrawerManager").apply { isAccessible = true }
        }.onFailure { log("no SkiaLayer.redrawerManager", it) }.getOrNull()

        private val managerClass = runCatching {
            Class.forName("org.jetbrains.skiko.redrawer.RedrawerManager")
        }.getOrNull()

        private val getRedrawer = runCatching {
            managerClass!!.getMethod("getRedrawer").apply { isAccessible = true }
        }.onFailure { log("no RedrawerManager.getRedrawer", it) }.getOrNull()

        private val managerDispose = runCatching {
            managerClass!!.getMethod("dispose").apply { isAccessible = true }
        }.onFailure { log("no RedrawerManager.dispose", it) }.getOrNull()

        private val findNext = runCatching {
            managerClass!!.getMethod("findNextWorkingRenderApi", Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        }.onFailure { log("no RedrawerManager.findNextWorkingRenderApi", it) }.getOrNull()

        private val redrawerClass = runCatching {
            Class.forName("org.jetbrains.skiko.redrawer.Redrawer")
        }.getOrNull()

        private val redrawerDispose = runCatching {
            redrawerClass!!.getMethod("dispose").apply { isAccessible = true }
        }.onFailure { log("no Redrawer.dispose", it) }.getOrNull()

        private val redrawerSetVisible = runCatching {
            redrawerClass!!.getMethod("setVisible", Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        }.getOrNull()

        private val redrawerSyncBounds = runCatching {
            redrawerClass!!.getMethod("syncBounds").apply { isAccessible = true }
        }.getOrNull()

        /**
         * The mark skiko's redrawers count frame time from. Compose's animations see that clock, so the stepped
         * frames must keep to it: a clock of their own would jump, and jump back again on show.
         */
        private val origin: TimeMark? = runCatching {
            val reading = Class.forName("org.jetbrains.skiko.redrawer.RedrawerKt")
                .getDeclaredField("initialTime")
                .apply { isAccessible = true }
                .getLong(null)
            TimeSource.Monotonic.ValueTimeMark::class.java
                .getDeclaredMethod("box-impl", Long::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .invoke(null, reading) as TimeMark
        }.onFailure { log("no frame clock origin; a minimized window keeps its renderer", it) }.getOrNull()

        val disposable: Boolean
            get() = managerField != null && getRedrawer != null && managerDispose != null &&
                findNext != null && redrawerDispose != null

        fun canStep(): Boolean = origin != null

        fun frameTime(): Long? = origin?.elapsedNow()?.inWholeNanoseconds

        /** Disposes [layer]'s renderer and leaves it with none; the layer itself stays usable. */
        fun disposeRenderer(layer: SkiaLayer): Boolean {
            if (!disposable) return false
            return runCatching {
                val manager = managerField!!.get(layer) ?: return false
                val redrawer = getRedrawer!!.invoke(manager) ?: return false
                // The redrawer first, which cancels its frame dispatcher; then the manager forgets it, so every
                // later invalidation reaches `redrawer?.needRender` on null.
                redrawerDispose!!.invoke(redrawer)
                managerDispose!!.invoke(manager)
                true
            }.onFailure { log("disposing the window renderer failed", it) }.getOrDefault(false)
        }

        /** Gives [layer] a new renderer of the API it had, as its own addNotify does on recreation. */
        fun recreateRenderer(layer: SkiaLayer): Boolean {
            if (!disposable) return false
            return runCatching {
                val manager = managerField!!.get(layer) ?: return false
                if (getRedrawer!!.invoke(manager) == null) findNext!!.invoke(manager, true)
                val redrawer = getRedrawer!!.invoke(manager) ?: return false
                redrawerSyncBounds?.invoke(redrawer)
                // Hidden-then-shown windows get this from skiko's own showing check; a restored minimized window,
                // which never stopped showing, does not.
                if (layer.isShowing) redrawerSetVisible?.invoke(redrawer, true)
                true
            }.onFailure { log("recreating the window renderer failed", it) }.getOrDefault(false)
        }

        private fun log(what: String, error: Throwable) {
            DesktopTrackLog.log("background memory: $what (${error.javaClass.simpleName}: ${error.message})")
        }
    }
}
