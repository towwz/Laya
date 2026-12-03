package com.music.laya.desktop

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * A web check (Tidal/Qobuz's Cloudflare captcha) in a WebKit window of Laya's own
 * (native/webcheck/LayaWebCheck.swift), whose traffic takes the same route as the rest of the app:
 * through the app VPN's tunnel when it is on, never around it. A check done in Safari ran outside
 * the tunnel while the session was asked for through it, and the broker refused the grant
 * ("Network changed during verification").
 */
internal object DesktopWebCheck {
    @Suppress("FunctionName")
    private interface Native_ : Library {
        fun laya_webcheck_supported(): Boolean
        fun laya_webcheck_open(url: String, proxyPort: Int, user: String, pass: String, title: String, callback: Answer): Boolean
        fun laya_webcheck_close()
    }

    fun interface Answer : Callback { fun invoke(value: String?) }

    private val native: Native_? by lazy {
        if (!DesktopPlatform.isMac) return@lazy null
        runCatching {
            Native.load(DesktopAnalysisRuntime.nativePath("laya_webcheck"), Native_::class.java,
                mapOf(Library.OPTION_STRING_ENCODING to "UTF-8"))
        }.onFailure { DesktopTrackLog.log("web check window unavailable: ${it.message}") }.getOrNull()
    }

    /** Whether this Mac can run the check in Laya's own window (macOS 14 and later). */
    val supported: Boolean get() = native?.laya_webcheck_supported() == true

    /** Held while a window is open: the native side calls it once. */
    @Volatile private var pending: Answer? = null

    /**
     * Opens [url] and waits for the page's answer: the callback URL or grant it hands back, or
     * null when the window is closed. Through the tunnel whenever the app VPN is on.
     */
    suspend fun run(url: String, title: String): String? {
        val lib = native ?: error("The check window is not available")
        val (port, login) = if (DesktopNetwork.vpnActive) {
            DesktopNetwork.tunnelLogin()?.let { (p, l) -> p to l }
                ?: error(DesktopStrings["lossless_verify_vpn_down", "The app VPN is not connected, so the check cannot run"])
        } else {
            0 to null
        }
        val answer = CompletableDeferred<String?>()
        val callback = Answer { value -> answer.complete(value?.takeIf(String::isNotEmpty)) }
        pending = callback
        try {
            val opened = lib.laya_webcheck_open(url, port, login?.userName.orEmpty(), login?.password?.let(::String).orEmpty(), title, callback)
            check(opened) { DesktopStrings["lossless_verify_window_failed", "The check window could not open"] }
            return suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { lib.laya_webcheck_close() }
                answer.invokeOnCompletion { cont.resumeWith(Result.success(answer.getCompleted())) }
            }
        } finally {
            pending = null
        }
    }
}
