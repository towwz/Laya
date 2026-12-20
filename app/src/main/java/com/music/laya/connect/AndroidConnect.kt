package com.music.laya.connect

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.music.laya.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Laya Connect on the phone: the setting, the shared [ConnectNode], and its Android parts (NSD,
 * SharedPreferences, a MediaController). The protocol is in `:shared`; see `docs/CONNECT.md`.
 *
 * It lives as long as the process: started from the Application when the setting is on. While
 * Laya plays, its media service keeps the process alive. A process that is frozen or killed in the
 * background is unreachable until Laya is opened again.
 */
object AndroidConnect {

    private const val PREFS = "laya_connect"
    private const val KEY_ENABLED = "connect_enabled"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var app: Context

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _state = MutableStateFlow(ConnectState())
    val state: StateFlow<ConnectState> = _state.asStateFlow()

    /** The picker, opened from the player's output drawer. */
    val pickerOpen = MutableStateFlow(false)

    /** One-off messages for the UI: handoff outcomes, worded. */
    val messages = MutableStateFlow<String?>(null)

    @Volatile private var node: ConnectNode? = null
    private var player: AndroidConnectPlayer? = null
    private var mirror: Job? = null

    private val prefs by lazy { app.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    private val store = object : ConnectStore {
        override fun get(key: String): String? = prefs.getString(key, null)
        override fun put(key: String, value: String?) {
            prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply()
        }
    }

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        _enabled.value = prefs.getBoolean(KEY_ENABLED, false)
        if (_enabled.value) startNode()
    }

    fun setEnabled(on: Boolean) {
        _enabled.value = on
        prefs.edit().putBoolean(KEY_ENABLED, on).apply()
        if (on) startNode() else stopNode()
    }

    private fun startNode() {
        if (node != null) return
        val bridge = AndroidConnectPlayer(app)
        player = bridge
        val created = ConnectNode(
            store = store,
            discovery = AndroidConnectDiscovery(app),
            player = bridge,
            deviceName = deviceName(),
            platform = ConnectPlatform.ANDROID,
        )
        node = created
        mirror = scope.launch {
            var lastNotice: Long? = null
            created.state.collect { s ->
                _state.value = s
                val notice = s.notice
                if (notice != null && notice.seq != lastNotice) {
                    lastNotice = notice.seq
                    messages.value = noticeText(notice)
                }
            }
        }
        created.start()
    }

    private fun stopNode() {
        val old = node ?: return
        node = null
        mirror?.cancel()
        mirror = null
        val oldPlayer = player
        player = null
        scope.launch(Dispatchers.IO) {
            old.stop()
            oldPlayer?.release()
        }
        _state.value = ConnectState()
    }

    fun sendTo(id: String) = node?.sendTo(id)
    fun takeFrom(id: String) = node?.takeFrom(id)
    fun forget(id: String) = node?.forget(id)
    fun control(id: String, action: ConnectAction, positionMs: Long? = null) = node?.control(id, action, positionMs)
    fun answerPairing(accept: Boolean) = node?.answerPairing(accept)
    fun cancelPairing() = node?.cancelPairing()
    fun positionOf(device: ConnectDevice): Long = node?.positionOf(device) ?: 0L

    private fun deviceName(): String {
        val named = runCatching { Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()
        return named?.takeIf { it.isNotBlank() } ?: Build.MODEL.orEmpty().ifBlank { "Android" }
    }

    fun reasonText(reason: String): String = app.getString(
        when (reason) {
            ConnectReason.BUSY -> R.string.connect_reason_busy
            ConnectReason.DECLINED -> R.string.connect_reason_declined
            ConnectReason.TIMEOUT -> R.string.connect_reason_timeout
            ConnectReason.NOTHING_PLAYING -> R.string.connect_reason_nothing
            ConnectReason.LOCAL_TRACK -> R.string.connect_reason_local
            ConnectReason.IN_PARTY -> R.string.connect_reason_party
            ConnectReason.VERSION -> R.string.connect_reason_version
            else -> R.string.connect_reason_unavailable
        },
    )

    private fun noticeText(notice: ConnectNotice): String = when (val outcome = notice.outcome) {
        is ConnectHandoff.Outcome.MovedTo -> app.getString(R.string.connect_moved_to, notice.peerName)
        is ConnectHandoff.Outcome.MovedHere -> app.getString(R.string.connect_moved_here, notice.peerName)
        is ConnectHandoff.Outcome.Failed -> app.getString(R.string.connect_failed, notice.peerName, reasonText(outcome.reason))
    }
}
