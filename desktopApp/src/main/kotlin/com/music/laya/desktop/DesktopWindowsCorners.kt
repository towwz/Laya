package com.music.laya.desktop

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary

/**
 * Windows 11's own rounded corners on a window without a frame, which it otherwise leaves square. An opaque window
 * gets rounded this way, with no transparent window needed; Windows 10 ignores the request and keeps it square.
 */
internal object DesktopWindowsCorners {
    private interface DwmApi : StdCallLibrary {
        fun DwmSetWindowAttribute(hwnd: Pointer, attribute: Int, value: IntByReference, size: Int): Int
    }

    private const val DWMWA_WINDOW_CORNER_PREFERENCE = 33
    private const val DWMWCP_ROUND = 2

    private val dwm: DwmApi? by lazy {
        if (!DesktopPlatform.isWindows) null else runCatching { Native.load("dwmapi", DwmApi::class.java) }.getOrNull()
    }

    fun round(window: java.awt.Window) {
        val api = dwm ?: return
        runCatching {
            val hwnd = Native.getWindowPointer(window) ?: return
            api.DwmSetWindowAttribute(hwnd, DWMWA_WINDOW_CORNER_PREFERENCE, IntByReference(DWMWCP_ROUND), 4)
        }.onFailure { DesktopTrackLog.log("Mini player: rounded corners unavailable (${it.message})") }
    }
}
