package com.music.laya.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.music.laya.connect.ConnectAction
import com.music.laya.connect.ConnectDevice
import com.music.laya.connect.ConnectPlatform
import com.music.laya.ui.icons.LayaIcons
import kotlinx.coroutines.delay

/**
 * Everything Laya Connect draws over the window: the pairing prompt, which can arrive at any time,
 * and the device picker when the now-playing screen opens it. One call in `DesktopApp`.
 */
@Composable
internal fun DesktopConnectOverlay() {
    val state by DesktopConnect.state.collectAsState()
    val pickerOpen by DesktopConnect.pickerOpen.collectAsState()
    if (pickerOpen) {
        DesktopDialogPanel(onDismiss = { DesktopConnect.pickerOpen.value = false }, maxWidth = 460, popup = true) {
            Column(Modifier.padding(horizontal = 22.dp, vertical = 22.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    DesktopStrings["d_connect", "Laya Connect"],
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(6.dp))
                DesktopConnectSection(onHandedOff = { DesktopConnect.pickerOpen.value = false })
            }
        }
    }
    val prompt = state.pairing ?: return
    DesktopDialogPanel(
        onDismiss = { if (prompt.incoming) DesktopConnect.answerPairing(false) else DesktopConnect.cancelPairing() },
        maxWidth = 400,
        popup = true,
    ) {
        Column(
            Modifier.padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                if (prompt.incoming) {
                    DesktopStrings.format("d_connect_pair_incoming", prompt.peerName, fallback = "%1\$s wants to connect")
                } else {
                    DesktopStrings.format("d_connect_pair_outgoing", prompt.peerName, fallback = "Pairing with %1\$s")
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                prompt.code.chunked(3).joinToString(" "),
                fontSize = 40.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 4.sp,
            )
            Text(
                if (prompt.incoming) {
                    DesktopStrings["d_connect_pair_incoming_hint", "Check that the other device shows the same code, then accept."]
                } else {
                    DesktopStrings.format(
                        "d_connect_pair_outgoing_hint",
                        prompt.peerName,
                        fallback = "Check that %1\$s shows the same code and accept there.",
                    )
                },
                color = DesktopSecondary,
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton(onClick = {
                    if (prompt.incoming) DesktopConnect.answerPairing(false) else DesktopConnect.cancelPairing()
                }) {
                    Text(
                        if (prompt.incoming) DesktopStrings["d_connect_decline", "Decline"] else DesktopStrings["cancel", "Cancel"],
                        color = Color.White,
                    )
                }
                if (prompt.incoming) {
                    Button(
                        onClick = { DesktopConnect.answerPairing(true) },
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.buttonColors(containerColor = DesktopAccent, contentColor = Color.Black),
                    ) { Text(DesktopStrings["d_connect_accept", "Accept"], fontWeight = FontWeight.SemiBold) }
                }
            }
        }
    }
}

/**
 * The devices list: this computer, then every Laya nearby, with what each one plays and, for the
 * one that is playing, its transport controls. Shown in the audio output dialog and the picker.
 */
@Composable
internal fun DesktopConnectSection(onHandedOff: () -> Unit = {}) {
    val enabled by DesktopConnect.enabled.collectAsState()
    val state by DesktopConnect.state.collectAsState()
    if (!enabled) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                .desktopRowClickable { DesktopConnect.setEnabled(true) }
                .padding(horizontal = panelInset(12.dp), vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(DesktopStrings["d_connect_turn_on", "Turn on Laya Connect"])
                Text(DesktopConnect.settingSubtitle(), color = DesktopSecondary, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.width(10.dp))
            Switch(checked = false, onCheckedChange = { DesktopConnect.setEnabled(it) })
        }
        return
    }
    val remote = state.remotePlaying
    DeviceRow(
        icon = { Icon(Icons.Rounded.Computer, null, Modifier.size(20.dp)) },
        name = DesktopStrings["d_connect_this_device", "This computer"],
        status = remote?.let {
            DesktopStrings.format("d_connect_bring_here", it.name, fallback = "Tap to move playback here from %1\$s")
        } ?: DesktopStrings["d_connect_playing_here", "Playing here"],
        chosen = remote == null,
        busy = remote != null && state.handoffPeer == remote.id,
    ) {
        if (remote != null) {
            DesktopConnect.takeFrom(remote.id)
            onHandedOff()
        }
    }
    if (state.error != null && !state.running) {
        Text(
            DesktopStrings["d_connect_start_failed", "Laya Connect couldn't start on this network."],
            color = DesktopDestructive,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = panelInset(12.dp)),
        )
    }
    val visible = state.devices.filter { it.online || it.paired }
    if (visible.isEmpty()) {
        Text(
            DesktopStrings["d_connect_searching", "Looking for Laya on this network…"],
            color = DesktopSecondary,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = panelInset(12.dp), vertical = 8.dp),
        )
    }
    visible.forEach { device ->
        DeviceRow(
            icon = {
                Icon(
                    if (device.platform == ConnectPlatform.ANDROID) Icons.Rounded.PhoneAndroid else Icons.Rounded.Devices,
                    null,
                    Modifier.size(20.dp),
                )
            },
            name = device.name,
            status = deviceStatus(device),
            chosen = device.isPlaying,
            busy = device.connecting || state.handoffPeer == device.id,
            enabled = device.online,
            trailing = if (device.paired) {
                {
                    TextButton(onClick = { DesktopConnect.forget(device.id) }) {
                        Text(DesktopStrings["d_connect_forget", "Forget"], color = DesktopSecondary, fontSize = 12.sp)
                    }
                }
            } else {
                null
            },
        ) {
            if (!device.isPlaying) {
                DesktopConnect.sendTo(device.id)
                if (device.paired) onHandedOff()
            }
        }
        if (device.connected && device.playback?.track != null) RemoteControls(device)
    }
}

@Composable
private fun deviceStatus(device: ConnectDevice): String {
    val track = device.playback?.track
    return when {
        !device.online -> DesktopStrings["d_connect_offline", "Not on this network"]
        device.isPlaying && track != null -> listOf(track.title, track.artist).filter { it.isNotBlank() }.joinToString(" · ")
        device.connected && track != null -> DesktopStrings.format("d_connect_paused", track.title, fallback = "Paused · %1\$s")
        device.paired -> DesktopStrings["d_connect_tap_to_play", "Tap to play there"]
        else -> DesktopStrings["d_connect_tap_to_pair", "Tap to pair"]
    }
}

@Composable
private fun DeviceRow(
    icon: @Composable () -> Unit,
    name: String,
    status: String,
    chosen: Boolean,
    busy: Boolean,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .desktopRowClickable(enabled = enabled && !busy, onClick = onClick)
            .padding(horizontal = panelInset(12.dp), vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icon()
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (enabled) Color.White else DesktopSecondary)
            Text(status, color = DesktopSecondary, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing?.invoke()
        when {
            busy -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
            chosen -> Icon(LayaIcons.Check, null, tint = Color.White, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun RemoteControls(device: ConnectDevice) {
    val duration = device.playback?.track?.durationMs ?: 0L
    var position by remember(device.id) { mutableLongStateOf(DesktopConnect.positionOf(device)) }
    var dragging by remember(device.id) { mutableStateOf<Float?>(null) }
    LaunchedEffect(device) {
        while (true) {
            position = DesktopConnect.positionOf(device)
            delay(500)
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = panelInset(12.dp))) {
        if (duration > 0) {
            Slider(
                value = dragging ?: (position.toFloat() / duration).coerceIn(0f, 1f),
                onValueChange = { dragging = it },
                onValueChangeFinished = {
                    dragging?.let { DesktopConnect.control(device.id, ConnectAction.SEEK, (it * duration).toLong()) }
                    dragging = null
                },
                colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White),
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { DesktopConnect.control(device.id, ConnectAction.PREVIOUS) }) {
                Icon(Icons.Rounded.SkipPrevious, DesktopStrings["d_connect_previous", "Previous"])
            }
            val playing = device.playback?.isPlaying == true
            IconButton(onClick = { DesktopConnect.control(device.id, if (playing) ConnectAction.PAUSE else ConnectAction.PLAY) }) {
                Icon(
                    if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    if (playing) DesktopStrings["d_connect_pause", "Pause"] else DesktopStrings["d_connect_play", "Play"],
                    Modifier.size(30.dp),
                )
            }
            IconButton(onClick = { DesktopConnect.control(device.id, ConnectAction.NEXT) }) {
                Icon(Icons.Rounded.SkipNext, DesktopStrings["d_connect_next", "Next"])
            }
        }
    }
}
