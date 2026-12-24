package com.music.laya.desktop

import java.io.IOException
import java.net.Authenticator
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The one place that decides how this process reaches the Internet.
 *
 * Direct: everything as before. App VPN (WireGuard, in-process): every outgoing connection goes to
 * the engine's loopback proxy, and when that proxy is not up — still starting, profile missing,
 * handshake failed — every connection goes to [BLOCKED_PORT], where nothing listens, so it fails
 * instead of leaving directly. Nothing here ever falls back to [Mode.DIRECT] on its own: only the
 * listener turning the VPN off in Settings does.
 *
 * Which client takes which route:
 * - Default [ProxySelector] → SOCKS5 (OkHttp, Ktor's OkHttp engine, Coil, URLConnection, JavaFX's
 *   WebView loader). The JDK's SOCKS client sends the hostname, so names are resolved in the tunnel,
 *   and takes the login from the default [Authenticator].
 * - java.net.http clients ignore SOCKS, so they are built with [javaHttpClient] → HTTP CONNECT.
 * - FFmpeg opens URLs natively; [ffmpegProxyUrl] goes into its `http_proxy` option.
 * - DNS: [DesktopDnsGuard] refuses every non-local name lookup while the VPN is on, so a client
 *   that somehow ignores the proxy fails to resolve rather than connecting directly.
 */
object DesktopNetwork {
    enum class Mode { DIRECT, VPN }

    /** What the routing decision currently looks like; never contains secrets. */
    sealed interface Route {
        data object Direct : Route
        /** VPN mode, engine not usable: every connection is refused. */
        data class Blocked(val reason: String) : Route
        data class Tunnel(val port: Int) : Route
    }

    /** Loopback port with nothing listening: connections there are refused at once. */
    const val BLOCKED_PORT = 9

    private const val KEY_MODE = "network_mode"

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    @Volatile var route: Route = Route.Direct
        private set

    /** Login for the engine's loopback proxy; random per launch, never stored. */
    @Volatile private var credentials: PasswordAuthentication? = null

    @Volatile private var installed = false

    /** Whether the saved setting asks for the app VPN. Read once at install, then changed only by [setMode]. */
    @Volatile var mode: Mode = Mode.DIRECT
        private set

    val vpnActive: Boolean get() = mode == Mode.VPN

    /**
     * Installs the process-wide hooks. Must run first in main, before anything opens a connection
     * or touches JavaFX.
     */
    fun install(savedMode: Mode = readSavedMode()) {
        if (installed) return
        installed = true
        // The JDK refuses Basic for proxies by default; the engine's loopback proxy needs it.
        System.setProperty("jdk.http.auth.tunneling.disabledSchemes", "")
        System.setProperty("jdk.http.auth.proxying.disabledSchemes", "")
        // JavaFX's WebView otherwise loads through a java.net.http client of its own, which cannot
        // use the SOCKS route; the URLConnection loader uses the default selector and authenticator.
        System.setProperty("com.sun.webkit.useHTTP2Loader", "false")
        // ...but that loader goes through HttpURLConnection, which silently drops a request's `Origin`
        // header as "restricted". WebKit sends one for every crossorigin script, gets no
        // Access-Control-Allow-Origin back, and blocks the script: Google's sign-in page lost its own
        // code that way, and its Next button did nothing. Read once, when HttpURLConnection loads.
        System.setProperty("sun.net.http.allowRestrictedHeaders", "true")
        // Never let a system-wide proxy setting decide for us.
        System.setProperty("java.net.useSystemProxies", "false")
        mode = savedMode
        route = if (savedMode == Mode.VPN) Route.Blocked(STARTING) else Route.Direct
        ProxySelector.setDefault(SocksSelector)
        Authenticator.setDefault(ProxyLogin)
    }

    fun readSavedMode(): Mode =
        runCatching { Mode.valueOf(DesktopPersistence().string(KEY_MODE, Mode.DIRECT.name)) }.getOrDefault(Mode.DIRECT)

    /** Saves and applies the listener's choice. Turning VPN on blocks until the engine reports in. */
    fun setMode(newMode: Mode) {
        DesktopPersistence().apply {
            saveString(KEY_MODE, newMode.name)
            // Written through before the relaunch that follows.
            runCatching { preferences.flush() }
        }
        applyMode(newMode)
    }

    /** Applies [newMode] to this process without saving it (tests, and [setMode]). */
    internal fun applyMode(newMode: Mode) {
        lock.withLock {
            mode = newMode
            route = if (newMode == Mode.VPN) Route.Blocked(STARTING) else Route.Direct
            if (newMode == Mode.DIRECT) credentials = null
            changed.signalAll()
        }
    }

    internal fun tunnelUp(port: Int, login: PasswordAuthentication) = lock.withLock {
        if (mode != Mode.VPN) return@withLock
        credentials = login
        route = Route.Tunnel(port)
        changed.signalAll()
    }

    /**
     * The engine is being (re)started: connections wait for it (see [currentRoute]) rather than
     * failing at once, as they would on a plain [tunnelDown].
     */
    internal fun tunnelStarting() = lock.withLock {
        if (mode != Mode.VPN) return@withLock
        route = Route.Blocked(STARTING)
        changed.signalAll()
    }

    internal fun tunnelDown(reason: String) = lock.withLock {
        if (mode != Mode.VPN) return@withLock
        route = Route.Blocked(reason)
        changed.signalAll()
    }

    /**
     * The route to use now. While the engine is still starting, waits up to [waitMs] for it so the
     * first requests of a launch do not fail needlessly; still blocked afterwards.
     */
    fun currentRoute(waitMs: Long = 15_000): Route = lock.withLock {
        var remaining = TimeUnit.MILLISECONDS.toNanos(waitMs)
        while (isStarting(route) && remaining > 0) remaining = changed.awaitNanos(remaining)
        route
    }

    /** Whether a connection can leave right now: direct, or the tunnel is up. Never waits. */
    fun routeUsable(): Boolean = mode == Mode.DIRECT || route is Route.Tunnel

    private fun isStarting(r: Route) = r is Route.Blocked && r.reason == STARTING

    const val STARTING = "starting"

    /** Loopback targets (the app's own local servers) never go through the tunnel. */
    fun isLocalHost(host: String?): Boolean {
        val h = host?.trim()?.removePrefix("[")?.removeSuffix("]")?.lowercase() ?: return false
        return h == "localhost" || h == "127.0.0.1" || h == "::1" || h == "0:0:0:0:0:0:0:1" ||
            h.startsWith("127.") || h.endsWith(".localhost")
    }

    /**
     * A private or link-local IP literal: a device on this network (Laya Connect's phone, found by mDNS). The
     * tunnel cannot reach it, so it is not sent there; it never leaves the LAN, so nothing about the listener's
     * own address is exposed. Literals only: a name is never resolved here, so DNS can't steer a request off the
     * tunnel.
     */
    fun isLanAddress(host: String?): Boolean {
        val h = host?.trim()?.removePrefix("[")?.removeSuffix("]") ?: return false
        val address = ipv4Literal(h) ?: if (h.contains(':')) {
            // Bracketed, the JDK reads it as an IPv6 literal or refuses it; it never turns to DNS.
            runCatching { java.net.InetAddress.getByName("[$h]") }.getOrNull()
        } else {
            null
        } ?: return false
        return address.isSiteLocalAddress || address.isLinkLocalAddress ||
            (address is java.net.Inet6Address && (address.address[0].toInt() and 0xfe) == 0xfc)
    }

    /** A dotted-quad IPv4 literal, built from its bytes, or null: `300.1.2.3` is not one, and is not looked up. */
    private fun ipv4Literal(h: String): java.net.InetAddress? {
        val parts = h.split('.')
        if (parts.size != 4) return null
        val bytes = parts.map { part ->
            if (part.isEmpty() || part.length > 3 || part.any { !it.isDigit() }) return null
            part.toInt().takeIf { it in 0..255 }?.toByte() ?: return null
        }
        return java.net.InetAddress.getByAddress(bytes.toByteArray())
    }

    private fun loopback(port: Int): SocketAddress = InetSocketAddress.createUnresolved("127.0.0.1", port)

    /** Default selector: SOCKS5 to the engine, or to the blocked port. */
    private object SocksSelector : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> {
            if (uri == null || isLocalHost(uri.host) || isLanAddress(uri.host)) return listOf(Proxy.NO_PROXY)
            return when (val r = currentRoute()) {
                Route.Direct -> listOf(Proxy.NO_PROXY)
                is Route.Tunnel -> listOf(Proxy(Proxy.Type.SOCKS, loopback(r.port)))
                is Route.Blocked -> listOf(Proxy(Proxy.Type.SOCKS, loopback(BLOCKED_PORT)))
            }
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
    }

    /** For java.net.http clients, which only speak to HTTP proxies. */
    val httpSelector: ProxySelector = object : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> {
            if (uri == null || isLocalHost(uri.host)) return listOf(Proxy.NO_PROXY)
            return when (val r = currentRoute()) {
                Route.Direct -> listOf(Proxy.NO_PROXY)
                is Route.Tunnel -> listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", r.port)))
                is Route.Blocked -> listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", BLOCKED_PORT)))
            }
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
    }

    /** Answers only the engine's own proxy challenge, never a remote server's. */
    private object ProxyLogin : Authenticator() {
        override fun getPasswordAuthentication(): PasswordAuthentication? {
            // The JDK's SOCKS client asks as a SERVER with protocol "SOCKS5"; HTTP CONNECT asks as PROXY.
            if (requestorType != RequestorType.PROXY && !requestingProtocol.equals("SOCKS5", ignoreCase = true)) return null
            if (!isLocalHost(requestingHost) && requestingSite?.isLoopbackAddress != true) return null
            val r = route as? Route.Tunnel ?: return null
            if (requestingPort != r.port) return null
            return credentials
        }
    }

    /**
     * The tunnel's loopback port and login, for a native component that must take the same route
     * (the lossless check's WebKit window). Null unless the tunnel is up. Never log it.
     */
    internal fun tunnelLogin(): Pair<Int, PasswordAuthentication>? {
        val r = route as? Route.Tunnel ?: return null
        return credentials?.let { r.port to it }
    }

    /** The authenticator to hand to java.net.http clients (they do not read the default one). */
    val authenticator: Authenticator get() = ProxyLogin

    /**
     * A java.net.http client builder already routed the way this process must go. It logs in to the
     * tunnel's proxy with a header, not an authenticator, so a caller's own `Authorization` header
     * still goes out (see [DesktopProxyLoginClient]).
     */
    fun javaHttpClient(): java.net.http.HttpClient.Builder =
        DesktopProxyLoginClient.Builder(java.net.http.HttpClient.newBuilder().proxy(httpSelector), ::proxyAuthorization)

    /** The `Proxy-Authorization` value for a request to [uri] through the tunnel, or null when it goes no proxy's way. */
    internal fun proxyAuthorization(uri: URI): String? {
        if (isLocalHost(uri.host)) return null
        if (route !is Route.Tunnel) return null
        val login = credentials ?: return null
        val pair = "${login.userName}:${String(login.password)}".toByteArray(Charsets.UTF_8)
        return "Basic " + java.util.Base64.getEncoder().encodeToString(pair)
    }

    /**
     * The `http_proxy` value FFmpeg must use for the next open, or null for direct.
     * Carries the per-launch loopback login; never log it.
     */
    fun ffmpegProxyUrl(): String? = when (val r = currentRoute()) {
        Route.Direct -> null
        is Route.Blocked -> "http://127.0.0.1:$BLOCKED_PORT"
        is Route.Tunnel -> credentials?.let {
            val user = java.net.URLEncoder.encode(it.userName, Charsets.UTF_8)
            val pass = java.net.URLEncoder.encode(String(it.password), Charsets.UTF_8)
            "http://$user:$pass@127.0.0.1:${r.port}"
        } ?: "http://127.0.0.1:$BLOCKED_PORT"
    }

    /**
     * Whether FFmpeg may open [url] itself in the current mode. With the VPN on only https (through
     * the CONNECT proxy) and local files are allowed: a raw tcp://, udp://, rtmp:// or plain http://
     * address would not go through the tunnel.
     */
    fun ffmpegMayOpen(url: String): Boolean {
        if (!vpnActive) return true
        val scheme = url.substringBefore("://", missingDelimiterValue = "").lowercase()
        return scheme.isEmpty() || scheme == "https" || scheme == "file"
    }

    /**
     * Routes one FFmpeg open. [windowed] opens read through the JVM ([DesktopRangeIo]) and need
     * nothing here; anything FFmpeg fetches itself gets the proxy and the whitelist, and an address
     * it could only reach directly is refused before it is opened.
     */
    fun applyToFfmpeg(options: org.bytedeco.ffmpeg.avutil.AVDictionary, url: String, windowed: Boolean) {
        if (!vpnActive) return
        check(windowed || ffmpegMayOpen(url)) { "this address cannot be reached through the app VPN" }
        org.bytedeco.ffmpeg.global.avutil.av_dict_set(options, "protocol_whitelist", FFMPEG_VPN_WHITELIST, 0)
        ffmpegProxyUrl()?.let { org.bytedeco.ffmpeg.global.avutil.av_dict_set(options, "http_proxy", it, 0) }
    }

    /** FFmpeg's protocol whitelist while the VPN is on (httpproxy carries the CONNECT). */
    const val FFMPEG_VPN_WHITELIST = "file,https,tls,tcp,httpproxy,crypto,data"
}
