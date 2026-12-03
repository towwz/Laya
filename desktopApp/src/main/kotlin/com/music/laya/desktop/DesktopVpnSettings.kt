package com.music.laya.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.io.File
import java.io.FilenameFilter

private val VpnGreen = Color(0xFF34C759)
private val VpnOrange = Color(0xFFFF9F0A)
private val VpnRed = Color(0xFFFF453A)

/** A .conf larger than this is not a WireGuard profile. */
private const val MAX_PROFILE_BYTES = 64 * 1024

/**
 * Settings → Connection: direct, or Laya's own WireGuard tunnel from an imported .conf.
 *
 * A mode change applies on relaunch ([onRelaunch]): connections already open (keep-alive pools in
 * several HTTP clients) would otherwise keep going the old way. A new profile while the tunnel is
 * on applies at once, since the old engine's connections die with it.
 */
@Composable
internal fun DesktopVpnSettings(onRelaunch: () -> Unit) {
    if (!DesktopWireGuard.supported) {
        Text(
            DesktopStrings["vpn_unsupported", "The app VPN needs the macOS build with its WireGuard engine."],
            color = DesktopSecondary,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(vertical = 12.dp),
        )
        return
    }
    val state by DesktopWireGuard.state.collectAsState()
    val running = DesktopNetwork.mode
    var chosen by remember { mutableStateOf(running) }
    var summary by remember { mutableStateOf<DesktopWireGuard.Summary?>(null) }
    var message by remember { mutableStateOf<Pair<String, Color>?>(null) }
    var confirmRelaunch by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var refresh by remember { mutableStateOf(0) }

    LaunchedEffect(refresh) {
        summary = withContext(Dispatchers.IO) { DesktopWireGuard.storedSummary() }
    }

    fun import(text: String?) {
        if (text.isNullOrBlank()) {
            message = DesktopStrings["vpn_import_empty", "Nothing to import"] to VpnRed
            return
        }
        DesktopWireGuard.importProfile(text)
            .onSuccess {
                summary = it
                message = DesktopStrings["vpn_import_ok", "Profile saved to the keychain"] to VpnGreen
                // Already tunneled: switch to the new profile now.
                if (running == DesktopNetwork.Mode.VPN) DesktopWireGuard.restart()
            }
            .onFailure { message = (it.message ?: "Invalid profile") to VpnRed }
    }

    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        // Status
        val (statusText, statusColor) = statusLine(running, state)
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
            Spacer(Modifier.size(10.dp).clip(CircleShape).background(statusColor))
            Spacer(Modifier.width(10.dp))
            Text(statusText, style = MaterialTheme.typography.bodyLarge)
        }
        if (running == DesktopNetwork.Mode.VPN && state is DesktopWireGuard.State.Failed) {
            SmallButton(DesktopStrings["vpn_retry", "Try again"]) { DesktopWireGuard.restart() }
        }

        // Where Laya's traffic comes out: asked over the app's own route, so with the VPN on it is
        // the tunnel's exit, and a failure means nothing gets out at all.
        val scope = androidx.compose.runtime.rememberCoroutineScope()
        var check by remember { mutableStateOf<Pair<String, Color>?>(null) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            SmallButton(DesktopStrings["vpn_check", "Check connection"]) {
                check = DesktopStrings["vpn_checking", "Checking…"] to DesktopSecondary
                scope.launch {
                    check = DesktopConnectionCheck.run().fold(
                        onSuccess = { exit ->
                            DesktopStrings.format(
                                "vpn_check_result", exit.ip, exit.countryName, exit.millis,
                                fallback = "Exit %1\$s · %2\$s · %3\$d ms",
                            ) + (if (DesktopNetwork.vpnActive) " · " + DesktopStrings["vpn_check_tunnel", "through WireGuard"] else "") to VpnGreen
                        },
                        onFailure = {
                            (if (DesktopNetwork.vpnActive) DesktopStrings["vpn_check_blocked", "No connection: Laya is offline (nothing leaves outside the tunnel)"]
                            else DesktopStrings["vpn_check_failed", "No connection"]) to VpnRed
                        },
                    )
                }
            }
        }
        check?.let { (text, color) ->
            Text(text, color = color, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp))
        }

        // Mode
        ModeRow(
            selected = chosen == DesktopNetwork.Mode.DIRECT,
            title = DesktopStrings["vpn_mode_direct", "Direct connection"],
            subtitle = DesktopStrings["vpn_mode_direct_sub", "Laya connects without a tunnel"],
        ) { chosen = DesktopNetwork.Mode.DIRECT }
        ModeRow(
            selected = chosen == DesktopNetwork.Mode.VPN,
            title = DesktopStrings["vpn_mode_wireguard", "WireGuard (Laya only)"],
            subtitle = DesktopStrings[
                "vpn_mode_wireguard_sub",
                "Sign-in, API, audio, downloads and images go through the tunnel. Other apps are not affected.",
            ],
            enabled = summary != null,
        ) { if (summary != null) chosen = DesktopNetwork.Mode.VPN }
        if (chosen != running) {
            Text(
                DesktopStrings["vpn_relaunch_needed", "Laya restarts to apply this."],
                color = VpnOrange,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 4.dp),
            )
            SmallButton(DesktopStrings["vpn_apply_relaunch", "Apply and restart"]) { confirmRelaunch = true }
        }

        // Profile
        Text(
            DesktopStrings["vpn_profile", "WireGuard profile"].uppercase(),
            color = DesktopSecondary,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(top = 18.dp, bottom = 6.dp),
        )
        val s = summary
        if (s == null) {
            Text(
                DesktopStrings["vpn_no_profile", "No profile. Import the .conf file your WireGuard provider gave you."],
                color = DesktopSecondary,
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            ProfileLine(DesktopStrings["vpn_endpoint", "Server"], s.endpoint)
            ProfileLine(DesktopStrings["vpn_address", "Address"], s.addresses.joinToString(", "))
            if (s.dns.isNotEmpty()) ProfileLine("DNS", s.dns.joinToString(", "))
            ProfileLine("AllowedIPs", s.allowedIps.joinToString(", "))
            if (s.presharedKey) ProfileLine(DesktopStrings["vpn_psk", "Preshared key"], DesktopStrings["vpn_yes", "Yes"])
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 10.dp)) {
            SmallButton(DesktopStrings["vpn_import_file", "Import .conf file…"]) {
                message = null
                val file = chooseConf() ?: return@SmallButton
                if (file.length() > MAX_PROFILE_BYTES) {
                    message = DesktopStrings["vpn_import_large", "That file is too large to be a WireGuard profile"] to VpnRed
                    return@SmallButton
                }
                val bytes = runCatching { file.readBytes() }.getOrNull()
                try {
                    import(bytes?.toString(Charsets.UTF_8))
                } finally {
                    bytes?.fill(0)
                }
            }
            SmallButton(DesktopStrings["vpn_import_paste", "Paste from clipboard"]) {
                message = null
                val text = runCatching {
                    Toolkit.getDefaultToolkit().systemClipboard.getData(DataFlavor.stringFlavor) as? String
                }.getOrNull()?.takeIf { it.length <= MAX_PROFILE_BYTES }
                import(text)
            }
            if (s != null) {
                SmallButton(DesktopStrings["vpn_remove", "Remove profile"], destructive = true) { confirmDelete = true }
            }
        }
        message?.let { (text, color) ->
            Text(text, color = color, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
        }
        Text(
            DesktopStrings[
                "vpn_fail_closed_note",
                "If the tunnel is down, Laya stays offline instead of connecting directly. " +
                    "The profile is kept only in your macOS keychain.",
            ],
            color = DesktopSecondary,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 14.dp),
        )
    }

    if (confirmRelaunch) {
        AlertDialog(
            onDismissRequest = { confirmRelaunch = false },
            title = { Text(DesktopStrings["vpn_relaunch_title", "Restart Laya?"]) },
            text = { Text(DesktopStrings["vpn_relaunch_body", "Laya will quit and open again with the new connection setting."]) },
            confirmButton = {
                TextButton(onClick = {
                    confirmRelaunch = false
                    DesktopNetwork.setMode(chosen)
                    onRelaunch()
                }) { Text(DesktopStrings["vpn_restart", "Restart"]) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRelaunch = false }) { Text(DesktopStrings["cancel", "Cancel"]) }
            },
        )
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(DesktopStrings["vpn_remove_title", "Remove the WireGuard profile?"]) },
            text = {
                Text(
                    if (running == DesktopNetwork.Mode.VPN) {
                        DesktopStrings[
                            "vpn_remove_body_on",
                            "The profile is deleted from the keychain. While WireGuard mode stays selected, Laya stays offline.",
                        ]
                    } else {
                        DesktopStrings["vpn_remove_body", "The profile is deleted from the keychain."]
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    DesktopWireGuard.deleteProfile()
                    if (running == DesktopNetwork.Mode.VPN) DesktopWireGuard.restart()
                    if (chosen == DesktopNetwork.Mode.VPN && running != DesktopNetwork.Mode.VPN) chosen = DesktopNetwork.Mode.DIRECT
                    message = null
                    refresh++
                }) { Text(DesktopStrings["vpn_remove", "Remove profile"], color = VpnRed) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text(DesktopStrings["cancel", "Cancel"]) }
            },
        )
    }
}

private fun statusLine(mode: DesktopNetwork.Mode, state: DesktopWireGuard.State): Pair<String, Color> {
    if (mode == DesktopNetwork.Mode.DIRECT) return DesktopStrings["vpn_status_direct", "Direct connection"] to DesktopSecondary
    return when (state) {
        DesktopWireGuard.State.Off, DesktopWireGuard.State.Starting ->
            DesktopStrings["vpn_status_starting", "WireGuard starting — Laya is offline until it is up"] to VpnOrange
        is DesktopWireGuard.State.Failed ->
            DesktopStrings["vpn_status_failed", "WireGuard failed — Laya is offline"] + ": " + state.message to VpnRed
        is DesktopWireGuard.State.Running -> when {
            state.handshakeAgeSec < 0 ->
                DesktopStrings["vpn_status_waiting", "WireGuard on — waiting for the first handshake"] to VpnOrange
            state.handshakeAgeSec > 180 ->
                DesktopStrings["vpn_status_stale", "WireGuard on — no recent handshake"] to VpnOrange
            else -> DesktopStrings["vpn_status_connected", "WireGuard connected"] +
                " · ↓ ${formatBytes(state.rxBytes)} ↑ ${formatBytes(state.txBytes)}" to VpnGreen
        }
    }
}

private fun formatBytes(n: Long): String = when {
    n >= 1L shl 30 -> "%.1f GB".format(n / (1L shl 30).toDouble())
    n >= 1L shl 20 -> "%.1f MB".format(n / (1L shl 20).toDouble())
    n >= 1L shl 10 -> "%.0f KB".format(n / (1L shl 10).toDouble())
    else -> "$n B"
}

private fun chooseConf(): File? {
    val dialog = FileDialog(null as Frame?, DesktopStrings["vpn_choose_conf", "Choose a WireGuard .conf file"], FileDialog.LOAD)
    dialog.filenameFilter = FilenameFilter { _, name -> name.endsWith(".conf", ignoreCase = true) }
    dialog.isVisible = true
    val name = dialog.file ?: return null
    return File(dialog.directory, name)
}

@Composable
private fun ModeRow(selected: Boolean, title: String, subtitle: String, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(enabled = enabled, onClick = onClick).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = selected,
            onClick = if (enabled) onClick else null,
            enabled = enabled,
            colors = RadioButtonDefaults.colors(selectedColor = DesktopAccent),
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = if (enabled) Color.Unspecified else DesktopSecondary)
            Text(subtitle, color = DesktopSecondary, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun ProfileLine(label: String, value: String) {
    Row(Modifier.padding(vertical = 2.dp)) {
        Text(label, color = DesktopSecondary, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(120.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SmallButton(label: String, destructive: Boolean = false, onClick: () -> Unit) {
    Text(
        label,
        color = if (destructive) VpnRed else Color.Black,
        fontWeight = FontWeight.SemiBold,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier
            .padding(top = 6.dp)
            .clip(CircleShape)
            .background(if (destructive) Color.White.copy(alpha = 0.08f) else DesktopAccent)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

/**
 * Quits and opens Laya again (macOS bundle). The helper waits for this process to be gone first,
 * so the new instance never overlaps the old one's connections. Outside a bundle (development
 * runs) it only quits.
 */
internal fun relaunchLaya(beforeExit: () -> Unit) {
    val launcher = System.getProperty("jpackage.app-path")?.let(::File)
    val bundle = generateSequence(launcher ?: File(System.getProperty("java.home").orEmpty())) { it.parentFile }
        .firstOrNull { it.name.endsWith(".app") }
    if (DesktopPlatform.isMac && bundle != null) {
        val pid = ProcessHandle.current().pid().toString()
        runCatching {
            ProcessBuilder(
                "/bin/sh", "-c",
                "while kill -0 \"$1\" 2>/dev/null; do sleep 0.2; done; exec /usr/bin/open \"$2\"",
                "laya-relaunch", pid, bundle.absolutePath,
            ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        }.onFailure { DesktopTrackLog.log("relaunch: ${it.javaClass.simpleName}") }
    }
    beforeExit()
    kotlin.system.exitProcess(0)
}

/** The address and country the internet sees Laya's traffic come from, over the app's own route. */
internal object DesktopConnectionCheck {
    data class Exit(val ip: String, val country: String, val countryName: String, val millis: Long)

    private val http by lazy {
        DesktopNetwork.javaHttpClient().connectTimeout(java.time.Duration.ofSeconds(10)).build()
    }

    suspend fun run(): Result<Exit> = withContext(Dispatchers.IO) {
        runCatching {
            val started = System.nanoTime()
            val response = http.send(
                java.net.http.HttpRequest.newBuilder(java.net.URI("https://www.cloudflare.com/cdn-cgi/trace"))
                    .timeout(java.time.Duration.ofSeconds(15)).GET().build(),
                java.net.http.HttpResponse.BodyHandlers.ofString(),
            )
            check(response.statusCode() == 200) { "HTTP ${response.statusCode()}" }
            val fields = parse(response.body())
            val ip = fields["ip"] ?: error("no address in the answer")
            val country = fields["loc"].orEmpty()
            val locale = java.util.Locale.forLanguageTag(DesktopStrings.resolvedTag())
            val name = if (country.length == 2) java.util.Locale.of("", country).getDisplayCountry(locale).ifBlank { country } else country
            Exit(ip, country, name, (System.nanoTime() - started) / 1_000_000)
        }
    }

    /** Cloudflare's trace: one `key=value` per line. */
    internal fun parse(body: String): Map<String, String> =
        body.lineSequence().mapNotNull { line -> line.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0].trim() to it[1].trim() } }.toMap()
}
