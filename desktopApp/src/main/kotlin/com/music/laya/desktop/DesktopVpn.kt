package com.music.laya.desktop

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Korean when the system language is Korean, English otherwise. */
internal fun vpnText(ko: String, en: String): String =
    if (Locale.getDefault().language == "ko") ko else en

/**
 * A WireGuard tunnel for Laya's own traffic, either only while a sign-in window is open ([Scope.LOGIN]) or for
 * the whole time the app runs ([Scope.ALL]).
 *
 * The tunnel is `laya-wg`, a small helper program built from `desktopApp/native/wireguard`. It runs
 * WireGuard inside its own process on a userspace network stack and listens on 127.0.0.1 only. It needs no
 * administrator rights and creates no system VPN, route or network adapter, so nothing outside Laya goes
 * through it. In [Scope.LOGIN] Laya starts it just before the sign-in window opens and stops it when the window
 * closes; in [Scope.ALL] it starts with the app and ends with it.
 */
internal object DesktopVpn {
    private const val KEY_ENABLED = "vpn_login_enabled"
    private const val KEY_PROFILE = "vpn_wireguard_profile"
    private const val KEY_PROFILE_PROTECTED = "vpn_wireguard_profile_protected"
    private const val KEY_SCOPE = "vpn_scope"

    /** A port nothing listens on: with the VPN required but unavailable, requests fail instead of going direct. */
    private const val UNREACHABLE_PORT = 1

    enum class Scope { LOGIN, ALL }

    /** java.util.prefs refuses values longer than 8192 characters. */
    const val MAX_PROFILE_CHARS = 8000

    private val persistence: DesktopPersistence get() = DesktopPersistence()

    var enabled: Boolean
        get() = persistence.boolean(KEY_ENABLED, false)
        set(value) = persistence.saveBoolean(KEY_ENABLED, value)

    /** Where the tunnel is used. [Scope.ALL] takes effect the next time Laya starts. */
    var scope: Scope
        get() = if (persistence.string(KEY_SCOPE) == "all") Scope.ALL else Scope.LOGIN
        set(value) = persistence.saveString(KEY_SCOPE, if (value == Scope.ALL) "all" else "login")

    @Volatile private var appWideSession: DesktopVpnSession? = null

    /** Why the whole-app tunnel did not start, or null. */
    @Volatile var appWideError: String? = null
        private set

    val appWideRunning: Boolean get() = appWideSession != null

    /**
     * The profile carries the WireGuard private key. On Windows it is kept sealed with DPAPI for the current
     * Windows user, as the Tidal/Qobuz sessions and the source list are; a profile stored in the clear by an
     * earlier build is sealed the first time it is read. Elsewhere it stays in the preferences as it was.
     */
    private fun savedProfile(): String? {
        val store = persistence
        DesktopPreferenceChunks.read(store.preferences, KEY_PROFILE_PROTECTED)?.let { sealed ->
            return runCatching { Base64.getDecoder().decode(sealed) }.getOrNull()
                ?.let(DesktopWindowsCrypto::unprotect)
                ?.toString(StandardCharsets.UTF_8)
                ?.takeIf { it.isNotBlank() }
        }
        val plain = store.string(KEY_PROFILE).takeIf { it.isNotBlank() } ?: return null
        if (DesktopPlatform.isWindows) runCatching { saveProfile(plain) }
        return plain
    }

    fun hasProfile(): Boolean = savedProfile() != null

    fun saveProfile(text: String) {
        val store = persistence
        if (!DesktopPlatform.isWindows) {
            store.saveString(KEY_PROFILE, text)
            return
        }
        val sealed = DesktopWindowsCrypto.protect(text.toByteArray(StandardCharsets.UTF_8))
            ?: throw IOException(
                vpnText(
                    "Windows가 VPN 설정을 암호화하지 못했습니다.",
                    "Windows could not protect the VPN profile.",
                ),
            )
        DesktopPreferenceChunks.write(store.preferences, KEY_PROFILE_PROTECTED, Base64.getEncoder().encodeToString(sealed))
        DesktopPreferenceChunks.remove(store.preferences, KEY_PROFILE)
    }

    fun clearProfile() {
        val store = persistence
        DesktopPreferenceChunks.remove(store.preferences, KEY_PROFILE_PROTECTED)
        DesktopPreferenceChunks.remove(store.preferences, KEY_PROFILE)
        enabled = false
    }

    /** Why [text] cannot be a WireGuard profile, or null when it looks like one. The helper checks it properly. */
    fun problemWith(text: String): String? {
        val lower = text.lowercase()
        return when {
            text.length > MAX_PROFILE_CHARS -> vpnText(
                "설정 파일이 너무 깁니다.",
                "That configuration file is too long.",
            )
            "[interface]" !in lower || "[peer]" !in lower || "privatekey" !in lower -> vpnText(
                "WireGuard 설정 파일(.conf)이 아닌 것 같습니다.",
                "That does not look like a WireGuard .conf file.",
            )
            else -> null
        }
    }

    /**
     * The helper program, copied out of the app's resources once and then reused. The file name carries a hash
     * of its contents, so a newer build never overwrites a copy another Laya window is running, nothing piles up
     * from one launch to the next, and the Windows firewall (which asks once per program path) asks once per
     * build. Null if this build has none.
     */
    private fun helperFile(): java.io.File? {
        val name = if (DesktopPlatform.isWindows) "laya-wg.exe" else "laya-wg"
        val bytes = DesktopVpn::class.java.getResourceAsStream("/native/$name")?.use { it.readBytes() } ?: return null
        val tag = MessageDigest.getInstance("SHA-256").digest(bytes).take(6).joinToString("") { "%02x".format(it) }
        val folder = java.io.File(System.getProperty("java.io.tmpdir"), "laya-wg")
        folder.mkdirs()
        val stem = name.substringBeforeLast('.')
        val target = java.io.File(folder, "$stem-$tag${name.substring(stem.length)}")
        if (!target.isFile || target.length() != bytes.size.toLong()) {
            val partial = java.io.File(folder, "$stem-$tag.part-${ProcessHandle.current().pid()}")
            partial.writeBytes(bytes)
            // Another window may have put the same file there first and be running it; that copy is as good.
            runCatching { Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            runCatching { partial.delete() }
            if (!target.isFile) return null
        }
        target.setExecutable(true)
        sweep(folder, keep = target)
        return target
    }

    /** Removes copies left by earlier builds and the per-launch folders an older version of this code made. */
    private fun sweep(folder: java.io.File, keep: java.io.File) {
        folder.listFiles()?.forEach { file ->
            if (file != keep && file.name.startsWith("laya-wg")) runCatching { file.delete() }
        }
        val leftovers = Regex("laya-wg-\\d+")
        java.io.File(System.getProperty("java.io.tmpdir")).listFiles()?.forEach { entry ->
            if (entry.isDirectory && leftovers.matches(entry.name)) runCatching { entry.deleteRecursively() }
        }
    }

    /** Starts the tunnel. Blocks for up to a few seconds, so call it off the UI thread. */
    fun start(check: Boolean): Result<DesktopVpnSession> = runCatching {
        val profile = savedProfile() ?: throw IOException(
            vpnText("저장된 WireGuard 설정이 없습니다.", "No WireGuard configuration is saved."),
        )
        val program = helperFile() ?: throw IOException(
            vpnText(
                "이 빌드에는 VPN 구성 요소(laya-wg)가 들어 있지 않습니다.",
                "This build does not include the VPN component (laya-wg).",
            ),
        )
        val process = ProcessBuilder(program.absolutePath)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        try {
            val request = buildJsonObject {
                put("profile", profile)
                put("openConnect", true)
                put("check", check)
                // The proxy then takes connections without credentials only from this process, not from
                // another program on the same computer.
                put("ownerPid", ProcessHandle.current().pid())
            }.toString()
            process.outputStream.write((request + "\n").toByteArray(Charsets.UTF_8))
            process.outputStream.flush()

            val reader = process.inputStream.bufferedReader(Charsets.UTF_8)
            val line: String? = try {
                CompletableFuture.supplyAsync { runCatching { reader.readLine() }.getOrNull() }
                    .get(if (check) 40L else 25L, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                throw IOException(vpnText("VPN 응답 시간이 초과되었습니다.", "The VPN took too long to start."))
            } catch (e: ExecutionException) {
                throw IOException(e.cause?.message ?: e.message)
            }
            if (line == null) {
                throw IOException(
                    vpnText("VPN 구성 요소가 응답 없이 종료되었습니다.", "The VPN component exited without answering."),
                )
            }

            val answer = Json.parseToJsonElement(line).jsonObject
            if (answer["ok"]?.jsonPrimitive?.booleanOrNull != true) {
                throw IOException(
                    answer["error"]?.jsonPrimitive?.contentOrNull
                        ?: vpnText("VPN을 시작하지 못했습니다.", "The VPN could not start."),
                )
            }
            val port = answer["port"]?.jsonPrimitive?.intOrNull
                ?: throw IOException(vpnText("VPN 포트를 알 수 없습니다.", "The VPN did not report a port."))
            DesktopVpnSession(
                process = process,
                port = port,
                tunnel = answer["tunnel"]?.jsonPrimitive?.booleanOrNull,
                lookupMs = answer["lookupMs"]?.jsonPrimitive?.longOrNull ?: 0L,
            )
        } catch (t: Throwable) {
            runCatching { process.destroyForcibly() }
            throw t
        }
    }

    /** Starts the tunnel, asks it to look a name up through the peer, and stops it again. */
    fun test(): Result<String> = start(check = true).mapCatching { session ->
        session.use {
            when (it.tunnel) {
                true -> vpnText(
                    "VPN 연결이 정상입니다. (이름 조회 ${it.lookupMs}ms)",
                    "The VPN works. (name lookup ${it.lookupMs} ms)",
                )
                else -> vpnText(
                    "VPN 구성 요소는 시작되었지만 서버가 응답하지 않았습니다. 키, 엔드포인트 주소, 방화벽을 확인해 주세요.",
                    "The VPN component started but the server did not answer. Check the keys, the endpoint " +
                        "address and any firewall.",
                )
            }
        }
    }

    /**
     * Called once from `main`, before anything touches the network. When the VPN is on for the whole app, starts
     * the tunnel and keeps it for the life of the process. If it is on but cannot start, every request is sent to
     * a closed port, so nothing quietly goes out directly; the reason is in [appWideError].
     */
    fun startAppWideIfEnabled() {
        if (!enabled || scope != Scope.ALL || !hasProfile()) return
        start(check = false).fold(
            onSuccess = { session ->
                appWideSession = session
                DesktopLoginProxy.activate(session.port)
                runCatching { DesktopTrackLog.log("vpn: Laya's traffic is routed through the WireGuard tunnel") }
            },
            onFailure = { error ->
                appWideError = error.message
                DesktopLoginProxy.activate(UNREACHABLE_PORT)
                runCatching { DesktopTrackLog.log("vpn: the tunnel could not start (${error.message}); traffic is blocked") }
            },
        )
    }

    /**
     * Called as a sign-in begins. When the listener has switched the VPN on, starts the tunnel and points the
     * sign-in window at it; the returned handle ends both. Null when the VPN is off. Throws if it is on but
     * cannot start, so a sign-in the listener wanted tunnelled never goes out directly.
     */
    fun beginSignIn(): AutoCloseable? {
        if (!enabled || scope != Scope.LOGIN || !hasProfile()) return null
        val session = start(check = false).getOrElse {
            throw IllegalStateException(
                vpnText(
                    "VPN을 시작하지 못해 로그인을 중단했습니다: ${it.message}",
                    "Sign-in was stopped because the VPN could not start: ${it.message}",
                ),
            )
        }
        DesktopLoginProxy.activate(session.port)
        DesktopTrackLog.log("sign-in: sign-in window routed through the app's WireGuard tunnel")
        return AutoCloseable {
            DesktopLoginProxy.deactivate()
            session.close()
        }
    }
}

/** A running `laya-wg`. Closing it closes the helper's input, which ends the tunnel. */
internal class DesktopVpnSession(
    private val process: Process,
    val port: Int,
    val tunnel: Boolean?,
    val lookupMs: Long,
) : AutoCloseable {
    override fun close() {
        runCatching { process.outputStream.close() }
        runCatching { if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly() }
    }
}

/**
 * The JVM's default proxy selector, made switchable. Every HTTP client in the app that does not name a proxy of
 * its own (OkHttp, `java.net.http`, `URLConnection`, JavaFX's WebView) asks it, so one switch covers them all.
 *
 * JavaFX's WebView builds one HTTP client at its first request and reads the default selector then, so the
 * selector has to be in place before any WebView exists ([install], from `main`) and has to change its answer
 * afterwards rather than be replaced. Normally it defers to whatever the JVM had; while a sign-in tunnel is
 * [activate]d it sends every non-loopback request through the helper's local CONNECT proxy.
 */
internal object DesktopLoginProxy : ProxySelector() {
    @Volatile private var proxy: Proxy? = null
    @Volatile private var original: ProxySelector? = null

    fun install() {
        val current = ProxySelector.getDefault()
        if (current !== this) original = current
        ProxySelector.setDefault(this)
    }

    fun activate(port: Int) {
        proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
    }

    fun deactivate() {
        proxy = null
    }

    override fun select(uri: URI?): List<Proxy> {
        val active = proxy
        if (active != null && uri != null && shouldTunnel(uri)) return listOf(active)
        return original?.select(uri) ?: listOf(Proxy.NO_PROXY)
    }

    /**
     * Secure web traffic to the internet. The local proxy only speaks CONNECT, so plain `http` is left alone, and
     * the computer itself and its own network (a NAS, a home server) are never sent through a tunnel to somewhere
     * else.
     */
    private fun shouldTunnel(uri: URI): Boolean {
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "wss") return false
        val host = uri.host ?: return false
        val name = host.lowercase()
        if (DIRECT_HOSTS.any { name == it || name.endsWith(".$it") }) return false
        return !isLocal(host)
    }

    /**
     * Kept off the tunnel on purpose.
     *
     * - Lyric translation is not region-locked.
     * - zarz.moe is the Tidal/Qobuz broker. Its captcha is solved in the listener's own browser, from their real
     *   address, and the broker then expects its later calls from that same address. Through the tunnel they
     *   differ, and it answers that the network changed.
     */
    private val DIRECT_HOSTS = setOf("translate.googleapis.com", "inputtools.google.com", "zarz.moe")

    override fun connectFailed(uri: URI?, address: SocketAddress?, failure: IOException?) {
        original?.connectFailed(uri, address, failure)
    }

    private fun isLocal(rawHost: String): Boolean {
        val host = rawHost.trim('[', ']').lowercase()
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".lan")) return true
        // A bare name such as "nas" can only be on the local network.
        if (!host.contains('.') && !host.contains(':')) return true
        if (host.contains(':')) {
            return host == "::1" || host.startsWith("fe80") || host.startsWith("fc") || host.startsWith("fd")
        }
        val parts = host.split('.')
        val octets = parts.mapNotNull { it.toIntOrNull()?.takeIf { n -> n in 0..255 } }
        if (parts.size == 4 && octets.size == 4) {
            val a = octets[0]
            val b = octets[1]
            return a == 0 || a == 10 || a == 127 || (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) || (a == 192 && b == 168)
        }
        return false
    }
}
