package com.music.laya.desktop

import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.platform.win32.Guid
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.Ole32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.ptr.PointerByReference
import kotlinx.coroutines.suspendCancellableCoroutine
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.concurrent.thread

/**
 * A page in a window of Laya's own on Windows, through the Edge WebView2 runtime the system already has, for
 * the Tidal/Qobuz Cloudflare check. That check passes in WebView2 (a real Edge, not one driven over DevTools)
 * where it never did in JavaFX's WebKit, so the listener no longer goes out to their browser and back.
 *
 * Bound straight to WebView2's COM interfaces with JNA — only the few calls this needs — on a thread of its own
 * that pumps Win32 messages, as WebView2 requires. The window stays hidden unless the check wants a click, and
 * closes itself once the page navigates to a URL starting with the callback, handing that URL back.
 */
internal object DesktopWebView2 {

    /** WebView2 could not start (no runtime, no loader): the caller goes back to the browser. */
    class Unavailable(message: String) : Exception(message)

    /** The listener closed the window before the check finished. Blank, so it reads as "Verification failed". */
    class Closed : Exception("")

    private val loader: NativeLibrary? by lazy {
        if (!DesktopPlatform.isWindows) return@lazy null
        runCatching { NativeLibrary.getInstance(DesktopAnalysisRuntime.nativePath("WebView2Loader")) }
            .onFailure { DesktopTrackLog.log("WebView2: loader unavailable: ${it.message}") }
            .getOrNull()
    }

    /** Whether this machine can show the window: Windows, the loader shipped, and a WebView2 runtime installed. */
    val available: Boolean by lazy {
        val lib = loader ?: return@lazy false
        runCatching {
            val out = PointerByReference()
            val hr = lib.getFunction("GetAvailableCoreWebView2BrowserVersionString").invokeInt(arrayOf(null, out))
            val version = out.value?.let { p -> p.getWideString(0).also { Ole32.INSTANCE.CoTaskMemFree(p) } }
            if (hr != 0 || version.isNullOrBlank()) {
                DesktopTrackLog.log("WebView2: no runtime (HRESULT 0x%08x)".format(hr))
                false
            } else {
                DesktopTrackLog.log("WebView2: runtime $version")
                true
            }
        }.getOrDefault(false)
    }

    /**
     * Cookies (Cloudflare's clearance among them) carry over between checks here: beside Laya's other data,
     * not under %LOCALAPPDATA%\Laya, which is the install folder.
     */
    private val userDataFolder: Path by lazy {
        DesktopAnalysisRuntime.analysisHome().toPath().resolveSibling("webview2").also { Files.createDirectories(it) }
    }

    /**
     * Shows [url] in a window titled [title] until the page navigates to a URL starting with [callbackPrefix],
     * and returns that URL. Throws [Unavailable] when WebView2 cannot start, [Closed] when the listener closes
     * the window; cancelling closes the window.
     */
    suspend fun awaitCallback(url: String, callbackPrefix: String, title: String): String {
        val lib = loader ?: throw Unavailable("WebView2 loader unavailable")
        return suspendCancellableCoroutine { cont ->
            val window = Window(lib, url, callbackPrefix, title) { result -> if (cont.isActive) cont.resumeWith(result) }
            cont.invokeOnCancellation { window.close() }
            thread(name = "webview2-verify", isDaemon = true) { window.run() }
        }
    }

    /** How long the check may run unseen before its window is shown. */
    // A check that passes by itself takes 7-10 s; one that wants a click never passes alone.
    private const val REVEAL_AFTER_MS = 20_000L
    private const val WM_REVEAL = WinUser.WM_USER + 1
    private const val WS_EX_LAYERED = 0x00080000
    private const val WS_EX_TRANSPARENT = 0x00000020
    private const val WS_EX_TOOLWINDOW = 0x00000080
    private const val WS_EX_NOACTIVATE = 0x08000000
    private const val LWA_ALPHA = 0x2
    private const val SW_SHOWNOACTIVATE = 4

    private const val E_NOINTERFACE = 0x80004002.toInt()
    private const val IID_IUNKNOWN = "{00000000-0000-0000-C000-000000000046}"
    private const val IID_ENVIRONMENT_COMPLETED = "{4E8A3389-C9D8-4BD2-B6B5-124FEE6CC14D}"
    private const val IID_CONTROLLER_COMPLETED = "{6C4819F3-C9B7-4260-8127-C9F5BDE7F68C}"
    private const val IID_NAVIGATION_STARTING = "{9ADBE429-F36D-432B-9DDC-F8881FBD76E3}"

    // Vtable slots, from WebView2.idl (IUnknown takes 0-2).
    private const val ADD_REF = 1
    private const val RELEASE = 2
    private const val ENVIRONMENT_CREATE_CONTROLLER = 3
    private const val CONTROLLER_PUT_BOUNDS = 6
    private const val CONTROLLER_CLOSE = 24
    private const val CONTROLLER_GET_WEBVIEW = 25
    private const val WEBVIEW_NAVIGATE = 5
    private const val WEBVIEW_ADD_NAVIGATION_STARTING = 7
    private const val NAVIGATION_GET_URI = 3
    private const val NAVIGATION_PUT_CANCEL = 8

    /** Calls method [slot] of the COM object this points at. */
    private fun Pointer.com(slot: Int, vararg args: Any?): Int =
        Function.getFunction(getPointer(0).getPointer(slot.toLong() * Native.POINTER_SIZE))
            .invokeInt(arrayOf<Any?>(this, *args))

    class RectByValue : WinDef.RECT(), Structure.ByValue

    // COM method shapes for the handlers below. JNA calls the single method of each.
    fun interface QueryInterface : Callback { fun invoke(self: Pointer, riid: Pointer?, out: Pointer?): Int }
    fun interface RefCount : Callback { fun invoke(self: Pointer): Int }
    fun interface CompletedInvoke : Callback { fun invoke(self: Pointer, hr: Int, result: Pointer?): Int }
    fun interface EventInvoke : Callback { fun invoke(self: Pointer, sender: Pointer?, args: Pointer?): Int }

    /**
     * A WebView2 handler: IUnknown plus one Invoke. Its lifetime is the window's ([keep] holds it), so the
     * reference count is not tracked.
     */
    private class Handler(iid: String, invoke: Callback, keep: MutableList<Any>) {
        val pointer: Pointer

        init {
            val query = QueryInterface { self, riid, out ->
                val asked = riid?.let { Guid.GUID(it).toGuidString() }
                if (out == null) return@QueryInterface E_NOINTERFACE
                if (asked.equals(iid, ignoreCase = true) || asked.equals(IID_IUNKNOWN, ignoreCase = true)) {
                    out.setPointer(0, self)
                    0
                } else {
                    out.setPointer(0, Pointer.NULL)
                    E_NOINTERFACE
                }
            }
            val count = RefCount { 1 }
            val vtable = Memory(4L * Native.POINTER_SIZE)
            listOf(query, count, count, invoke).forEachIndexed { i, cb ->
                vtable.setPointer(i.toLong() * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(cb))
            }
            pointer = Memory(Native.POINTER_SIZE.toLong()).also { it.setPointer(0, vtable) }
            keep.addAll(listOf(query, count, invoke, vtable, pointer))
        }
    }

    private class Window(
        private val lib: NativeLibrary,
        private val url: String,
        private val callbackPrefix: String,
        private val title: String,
        private val done: (Result<String>) -> Unit,
    ) {
        private val user32 = User32.INSTANCE
        private val keep = mutableListOf<Any>()
        @Volatile private var hwnd: WinDef.HWND? = null
        @Volatile private var closing = false
        private var finished = false
        private var revealed = false
        private var startedAt = 0L
        private var environment: Pointer? = null
        private var controller: Pointer? = null
        private var webview: Pointer? = null

        private fun finish(result: Result<String>) {
            if (finished) return
            finished = true
            done(result)
        }

        /** From any thread. */
        fun close() {
            closing = true
            hwnd?.let { user32.PostMessage(it, WinUser.WM_CLOSE, null, null) }
        }

        fun run() {
            Ole32.INSTANCE.CoInitializeEx(Pointer.NULL, Ole32.COINIT_APARTMENTTHREADED)
            val instance = Kernel32.INSTANCE.GetModuleHandle(null)
            // A class of its own per window: a class keeps the window procedure it was registered with.
            val className = "LayaWebView2-" + UUID.randomUUID()
            try {
                val proc = WinUser.WindowProc { h, msg, wParam, lParam -> onMessage(h, msg, wParam, lParam) }
                keep.add(proc)
                val windowClass = WinUser.WNDCLASSEX().apply {
                    hInstance = instance
                    lpfnWndProc = proc
                    lpszClassName = className
                }
                if (user32.RegisterClassEx(windowClass) == null) throw Unavailable("could not register the window class")
                val scale = runCatching {
                    NativeLibrary.getInstance("user32").getFunction("GetDpiForSystem").invokeInt(emptyArray()) / 96.0
                }.getOrDefault(1.0)
                val width = (520 * scale).toInt()
                val height = (760 * scale).toInt()
                val x = ((user32.GetSystemMetrics(WinUser.SM_CXSCREEN) - width) / 2).coerceAtLeast(0)
                val y = ((user32.GetSystemMetrics(WinUser.SM_CYSCREEN) - height) / 2).coerceAtLeast(0)
                val created = user32.CreateWindowEx(
                    WS_EX_LAYERED or WS_EX_TRANSPARENT or WS_EX_TOOLWINDOW or WS_EX_NOACTIVATE,
                    className, title, WinUser.WS_OVERLAPPEDWINDOW,
                    x, y, width, height, null, null, instance, null,
                ) ?: throw Unavailable("could not create the window")
                user32.SetLayeredWindowAttributes(created, 0, 0, LWA_ALPHA)
                hwnd = created
                if (closing) user32.DestroyWindow(created)
                else startEnvironment(created)
                val msg = WinUser.MSG()
                while (user32.GetMessage(msg, null, 0, 0) > 0) {
                    user32.TranslateMessage(msg)
                    user32.DispatchMessage(msg)
                }
            } catch (e: Throwable) {
                finish(Result.failure(if (e is Unavailable) e else Unavailable(e.message ?: e.toString())))
                hwnd?.let { if (user32.IsWindow(it)) user32.DestroyWindow(it) }
            } finally {
                release()
                user32.UnregisterClass(className, instance)
                Ole32.INSTANCE.CoUninitialize()
                finish(Result.failure(Closed()))
            }
        }

        private fun startEnvironment(window: WinDef.HWND) {
            val onEnvironment = CompletedInvoke { _, hr, env ->
                if (hr != 0 || env == null) {
                    fail(window, "WebView2 environment failed (HRESULT 0x%08x)".format(hr))
                } else {
                    env.com(ADD_REF)
                    environment = env
                    val created = env.com(ENVIRONMENT_CREATE_CONTROLLER, window.pointer, controllerHandler(window).pointer)
                    if (created != 0) fail(window, "WebView2 controller failed (HRESULT 0x%08x)".format(created))
                }
                0
            }
            val handler = Handler(IID_ENVIRONMENT_COMPLETED, onEnvironment, keep)
            val hr = lib.getFunction("CreateCoreWebView2EnvironmentWithOptions")
                .invokeInt(arrayOf(null, WString(userDataFolder.toString()), null, handler.pointer))
            if (hr != 0) fail(window, "WebView2 did not start (HRESULT 0x%08x)".format(hr))
        }

        private fun controllerHandler(window: WinDef.HWND): Handler {
            val onController = CompletedInvoke { _, hr, created ->
                if (closing) {
                    user32.DestroyWindow(window)
                } else if (hr != 0 || created == null) {
                    fail(window, "WebView2 controller failed (HRESULT 0x%08x)".format(hr))
                } else {
                    created.com(ADD_REF)
                    controller = created
                    val out = PointerByReference()
                    created.com(CONTROLLER_GET_WEBVIEW, out)
                    val view = out.value
                    if (view == null) {
                        fail(window, "WebView2 gave no webview")
                    } else {
                        webview = view
                        view.com(WEBVIEW_ADD_NAVIGATION_STARTING, navigationHandler(window).pointer, Memory(8))
                        fitToWindow(window)
                        view.com(WEBVIEW_NAVIGATE, WString(url))
                        startedAt = System.currentTimeMillis()
                        // Unseen at first: Cloudflare usually passes on its own, and the window closes before anyone
                        // sees it. A hidden window pauses the page, so it is shown, but fully transparent, click-through
                        // and off the taskbar; made solid only if the check still waits after a while (it wants a click).
                        user32.ShowWindow(window, SW_SHOWNOACTIVATE)
                        thread(name = "webview2-reveal", isDaemon = true) {
                            Thread.sleep(REVEAL_AFTER_MS)
                            user32.PostMessage(window, WM_REVEAL, null, null)
                        }
                    }
                }
                0
            }
            return Handler(IID_CONTROLLER_COMPLETED, onController, keep)
        }

        private fun navigationHandler(window: WinDef.HWND): Handler {
            val onNavigation = EventInvoke { _, _, args ->
                if (args != null) {
                    val out = PointerByReference()
                    args.com(NAVIGATION_GET_URI, out)
                    val target = out.value?.let { p -> p.getWideString(0).also { Ole32.INSTANCE.CoTaskMemFree(p) } }
                    if (target != null && target.startsWith(callbackPrefix)) {
                        args.com(NAVIGATION_PUT_CANCEL, 1)
                        DesktopTrackLog.log(
                            "WebView2: check finished in ${System.currentTimeMillis() - startedAt}ms" +
                                if (revealed) " (window was shown)" else " without showing the window",
                        )
                        finish(Result.success(target))
                        user32.PostMessage(window, WinUser.WM_CLOSE, null, null)
                    }
                }
                0
            }
            return Handler(IID_NAVIGATION_STARTING, onNavigation, keep)
        }

        private fun fail(window: WinDef.HWND, message: String) {
            DesktopTrackLog.log("WebView2: $message")
            finish(Result.failure(Unavailable(message)))
            user32.DestroyWindow(window)
        }

        private fun fitToWindow(window: WinDef.HWND) {
            val ctrl = controller ?: return
            val rect = WinDef.RECT()
            user32.GetClientRect(window, rect)
            ctrl.com(CONTROLLER_PUT_BOUNDS, RectByValue().apply {
                left = rect.left; top = rect.top; right = rect.right; bottom = rect.bottom
            })
        }

        private fun onMessage(h: WinDef.HWND, msg: Int, wParam: WinDef.WPARAM?, lParam: WinDef.LPARAM?): WinDef.LRESULT {
            when (msg) {
                WinUser.WM_SIZE -> fitToWindow(h)
                WM_REVEAL -> if (!finished && !revealed) {
                    revealed = true
                    DesktopTrackLog.log("WebView2: check still waiting after ${REVEAL_AFTER_MS}ms; showing the window")
                    user32.ShowWindow(h, WinUser.SW_HIDE)
                    user32.SetWindowLong(h, WinUser.GWL_EXSTYLE, WS_EX_LAYERED)
                    user32.SetLayeredWindowAttributes(h, 0, 255.toByte(), LWA_ALPHA)
                    user32.ShowWindow(h, WinUser.SW_SHOW)
                    user32.SetForegroundWindow(h)
                }
                WinUser.WM_DESTROY -> {
                    release()
                    user32.PostQuitMessage(0)
                    return WinDef.LRESULT(0)
                }
            }
            return user32.DefWindowProc(h, msg, wParam, lParam)
        }

        private fun release() {
            controller?.let { it.com(CONTROLLER_CLOSE); it.com(RELEASE) }
            webview?.com(RELEASE)
            environment?.com(RELEASE)
            controller = null
            webview = null
            environment = null
        }
    }
}
