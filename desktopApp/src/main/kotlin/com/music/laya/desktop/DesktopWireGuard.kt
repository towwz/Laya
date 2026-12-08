package com.music.laya.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.PasswordAuthentication
import java.security.SecureRandom
import java.util.Base64

/**
 * The app-only WireGuard connection: wireguard-go on a userspace network stack (WireGuard/, built
 * into libytmuwg.dylib), exposing an authenticated SOCKS5 / HTTP CONNECT proxy on 127.0.0.1 for
 * this process. No system VPN, no Network Extension, no TUN, no administrator rights.
 *
 * The profile (.conf, with the private key) lives only in the login keychain. It is read when the
 * engine starts and handed straight to the engine; it is never written to disk, preferences or logs.
 */
object DesktopWireGuard {
    private const val KEYCHAIN_ACCOUNT = "wireguard-profile"
    private const val STALE_HANDSHAKE_SEC = 180L

    /** What Settings shows. Carries no key material. */
    data class Summary(
        val addresses: List<String>,
        val dns: List<String>,
        val endpoint: String,
        val allowedIps: List<String>,
        val mtu: Int,
        val presharedKey: Boolean,
    )

    sealed interface State {
        data object Off : State
        data object Starting : State
        data class Running(val port: Int, val handshakeAgeSec: Long, val rxBytes: Long, val txBytes: Long) : State
        data class Failed(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Off)
    val state: StateFlow<State> = _state.asStateFlow()

    @Suppress("FunctionName")
    private interface Engine : Library {
        fun YTMUWGInspect(text: String): Pointer?
        fun YTMUWGStart(text: String, user: String, pass: String, listenerFd: Int, port: Int): Int
        fun YTMUWGStatus(): Pointer?
        fun YTMUWGRebind(): Int
        fun YTMUWGRedact(text: String): Pointer?
        fun YTMUWGStop()
        fun YTMUWGFree(p: Pointer?)
    }

    private val engine: Engine? by lazy {
        if (!DesktopPlatform.isMac) return@lazy null
        runCatching {
            Native.load(
                DesktopAnalysisRuntime.nativePath("ytmuwg"),
                Engine::class.java,
                mapOf(Library.OPTION_STRING_ENCODING to "UTF-8"),
            )
        }.onFailure { DesktopTrackLog.log("wireguard: engine library unavailable (${it.javaClass.simpleName})") }
            .getOrNull()
    }

    /** Whether this build can run the app VPN at all (macOS with the engine library and a keychain). */
    val supported: Boolean get() = engine != null && DesktopKeychain.available

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchdog: Job? = null
    private val json = Json { ignoreUnknownKeys = true }

    private fun Engine.take(p: Pointer?): String? = p?.let { try { it.getString(0, "UTF-8") } finally { YTMUWGFree(it) } }

    /** Error text with anything that could be key material or an address masked out. */
    private fun redact(text: String): String = engine?.let { e -> e.take(e.YTMUWGRedact(text)) } ?: "error"

    /** Parses [conf] without storing it. Fails with a message safe to show. */
    fun inspect(conf: String): Result<Summary> = runCatching {
        val e = engine ?: error("WireGuard is not available in this build")
        val obj = json.parseToJsonElement(e.take(e.YTMUWGInspect(conf)) ?: error("no answer")).jsonObject
        if (obj["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            error(redact(obj["error"]?.jsonPrimitive?.content ?: "invalid profile"))
        }
        obj.toSummary()
    }

    private fun JsonObject.toSummary() = Summary(
        addresses = this["addresses"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
        dns = this["dns"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
        endpoint = this["endpoint"]?.jsonPrimitive?.content.orEmpty(),
        allowedIps = this["allowedIPs"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
        mtu = this["mtu"]?.jsonPrimitive?.intOrNull ?: 0,
        presharedKey = this["presharedKey"]?.jsonPrimitive?.booleanOrNull == true,
    )

    fun hasProfile(): Boolean = DesktopKeychain.read(KEYCHAIN_ACCOUNT)?.also { it.fill(0) } != null

    /** The stored profile's summary, or null when none is stored. */
    fun storedSummary(): Summary? {
        val bytes = DesktopKeychain.read(KEYCHAIN_ACCOUNT) ?: return null
        return try { inspect(String(bytes, Charsets.UTF_8)).getOrNull() } finally { bytes.fill(0) }
    }

    /** Validates and stores [conf] in the keychain, replacing any earlier profile. */
    fun importProfile(conf: String): Result<Summary> = inspect(conf).mapCatching { summary ->
        val bytes = conf.toByteArray(Charsets.UTF_8)
        try {
            check(DesktopKeychain.write(KEYCHAIN_ACCOUNT, bytes)) { "Could not save the profile to the keychain" }
        } finally {
            bytes.fill(0)
        }
        summary
    }

    fun deleteProfile(): Boolean = DesktopKeychain.delete(KEYCHAIN_ACCOUNT)

    /** Called once at launch, after [DesktopNetwork.install]. */
    fun startIfEnabled() {
        if (DesktopNetwork.vpnActive) restart()
    }

    /**
     * (Re)starts the engine with the stored profile. Until it is up, [DesktopNetwork] keeps every
     * connection blocked; when it fails it stays blocked and says why.
     */
    fun restart(profile: () -> ByteArray? = { DesktopKeychain.read(KEYCHAIN_ACCOUNT) }) {
        scope.launch {
            stopEngine()
            // stopEngine() left the route "stopped", which fails every connection at once: at launch
            // that was everything the app asked for in the seconds the keychain and the handshake take.
            DesktopNetwork.tunnelStarting()
            _state.value = State.Starting
            val e = engine
            if (e == null) return@launch fail("WireGuard is not available in this build")
            val conf = profile()
                ?: return@launch fail("No WireGuard profile. Import a .conf file first.")
            val user = randomToken()
            val pass = randomToken()
            val port = try {
                e.YTMUWGStart(String(conf, Charsets.UTF_8), user, pass, -1, 0)
            } finally {
                conf.fill(0)
            }
            if (port <= 0) {
                val status = e.take(e.YTMUWGStatus())?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }
                return@launch fail(redact(status?.get("error")?.jsonPrimitive?.content ?: "the engine did not start"))
            }
            DesktopNetwork.tunnelUp(port, PasswordAuthentication(user, pass.toCharArray()))
            _state.value = State.Running(port, -1, 0, 0)
            DesktopTrackLog.log("wireguard: engine started")
            startWatchdog(port)
        }
    }

    /** Stops the engine. The route stays blocked unless the listener chose direct. */
    fun stop() {
        scope.launch {
            stopEngine()
            _state.value = State.Off
        }
    }

    private fun stopEngine() {
        watchdog?.cancel()
        watchdog = null
        engine?.YTMUWGStop()
        DesktopNetwork.tunnelDown("stopped")
    }

    private fun fail(message: String) {
        DesktopNetwork.tunnelDown(message)
        _state.value = State.Failed(message)
        DesktopTrackLog.log("wireguard: $message")
    }

    /** Polls the engine; a handshake gone stale (sleep, network change) gets its UDP socket rebound. */
    private fun startWatchdog(port: Int) {
        watchdog = scope.launch {
            var lastRebind = 0L
            while (isActive) {
                delay(5_000)
                val e = engine ?: break
                val status = e.take(e.YTMUWGStatus())
                    ?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() } ?: continue
                if (status["running"]?.jsonPrimitive?.booleanOrNull != true) {
                    fail("WireGuard stopped")
                    break
                }
                val age = status["handshakeAgeSec"]?.jsonPrimitive?.longOrNull ?: -1
                _state.value = State.Running(
                    port,
                    age,
                    status["wgRxBytes"]?.jsonPrimitive?.longOrNull ?: 0,
                    status["wgTxBytes"]?.jsonPrimitive?.longOrNull ?: 0,
                )
                val now = System.currentTimeMillis()
                if (age > STALE_HANDSHAKE_SEC && now - lastRebind > 60_000) {
                    lastRebind = now
                    e.YTMUWGRebind()
                }
            }
        }
    }

    private fun randomToken(): String {
        val bytes = ByteArray(24).also(SecureRandom()::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
