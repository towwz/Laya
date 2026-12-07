package com.music.laya.desktop

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Which graphics API skiko draws the window with.
 *
 * Automatic is skiko's own pick (DirectX on Windows, Metal on macOS). On some GPUs and drivers that pick shows a
 * black or blank window, or a mini player that never paints; another API or software drawing is the way round it.
 * Skiko on macOS draws with Metal or in software only, so OpenGL is not offered there. Skiko reads its
 * choice once, when it first loads, so a change here takes effect at the next start.
 */
internal enum class DesktopRenderApi(val key: String, val skikoName: String?) {
    AUTO("auto", null),
    DIRECTX("directx", "DIRECT3D"),
    METAL("metal", "METAL"),
    OPENGL("opengl", "OPENGL"),
    SOFTWARE("software", "SOFTWARE"),
    ;

    val label: String
        get() = when (this) {
            AUTO -> DesktopStrings["d_render_auto", "Automatic"]
            DIRECTX -> "DirectX"
            METAL -> "Metal"
            OPENGL -> "OpenGL"
            SOFTWARE -> DesktopStrings["d_render_software", "Software"]
        }

    companion object {
        fun of(key: String?): DesktopRenderApi = entries.firstOrNull { it.key == key } ?: AUTO

        /** The choices that mean something here: DirectX is Windows-only, Metal macOS-only, OpenGL not on macOS. */
        val offered: List<DesktopRenderApi>
            get() = entries.filter {
                when (it) {
                    DIRECTX -> DesktopPlatform.isWindows
                    METAL -> DesktopPlatform.isMac
                    OPENGL -> !DesktopPlatform.isMac
                    else -> true
                }
            }
    }
}

internal object DesktopRenderSetting {
    private const val KEY = "render_api"

    private val _selected = MutableStateFlow(DesktopRenderApi.AUTO)
    val selected: StateFlow<DesktopRenderApi> = _selected.asStateFlow()

    /** What this run started with: the setting as it was, or what the environment forced over it. */
    var startedWith: DesktopRenderApi = DesktopRenderApi.AUTO
        private set

    /** Set from outside Laya (`SKIKO_RENDER_API` or `-Dskiko.renderApi`), which then wins over the setting. */
    var overriddenBy: String? = null
        private set

    /**
     * Whether this run draws in software. Software drawing cannot see through a transparent window and fills it
     * with gray instead, so windows are made opaque while it is on.
     */
    val drawsInSoftware: Boolean
        get() = (overriddenBy ?: startedWith.skikoName).orEmpty().startsWith("SOFTWARE", ignoreCase = true)

    /** The API the window actually ended up drawing with, once it exists; see [recordActual]. */
    @Volatile
    var actual: String? = null
        private set

    /** Before anything touches skiko: [main] calls this first. */
    fun apply(persistence: DesktopPersistence = DesktopPersistence()) {
        // A choice this platform does not draw with (a setting carried over) is Automatic.
        val chosen = DesktopRenderApi.of(persistence.string(KEY)).takeIf { it in DesktopRenderApi.offered } ?: DesktopRenderApi.AUTO
        _selected.value = chosen
        startedWith = chosen
        overriddenBy = System.getProperty("skiko.renderApi")?.takeIf(String::isNotBlank)
            ?: System.getenv("SKIKO_RENDER_API")?.takeIf(String::isNotBlank)
        if (overriddenBy == null) {
            chosen.skikoName?.let { System.setProperty("skiko.renderApi", it) }
        }
    }

    fun set(api: DesktopRenderApi, persistence: DesktopPersistence = DesktopPersistence()) {
        _selected.value = api
        persistence.saveString(KEY, api.key)
    }

    /** Skiko's own description of the device and driver it drew with, for the problem report. */
    @Volatile
    var renderInfo: String? = null
        private set

    fun recordActual(window: java.awt.Window) {
        val api = (window as? androidx.compose.ui.awt.ComposeWindow)?.renderApi?.name ?: return
        renderInfo = findSkiaLayer(window)?.let { runCatching { it.renderInfo }.getOrNull() }
        if (actual == api) return
        actual = api
        DesktopTrackLog.log("Render: drawing with $api (setting ${startedWith.key}" +
            (overriddenBy?.let { ", forced by environment: $it" } ?: "") + ")")
    }

    private fun findSkiaLayer(component: java.awt.Component): org.jetbrains.skiko.SkiaLayer? = when (component) {
        is org.jetbrains.skiko.SkiaLayer -> component
        is java.awt.Container -> component.components.firstNotNullOfOrNull(::findSkiaLayer)
        else -> null
    }
}
