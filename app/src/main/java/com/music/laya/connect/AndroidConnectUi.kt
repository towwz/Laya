package com.music.laya.connect

import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.music.laya.R
import com.music.laya.ui.screens.SettingsRow
import kotlinx.coroutines.delay

/** Settings → Laya Connect. Off by default. */
@Composable
fun ConnectSettingsRow() {
    val context = LocalContext.current
    val enabled by AndroidConnect.enabled.collectAsState()
    // Android 17 asks before an app reaches the local network; earlier releases let it through.
    val askLocalNetwork = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) AndroidConnect.setEnabled(true)
    }
    fun turn(on: Boolean) {
        val needsGrant = on && Build.VERSION.SDK_INT >= 37 &&
            ContextCompat.checkSelfPermission(context, LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED
        if (needsGrant) askLocalNetwork.launch(LOCAL_NETWORK) else AndroidConnect.setEnabled(on)
    }
    SettingsRow(
        icon = Icons.Rounded.Devices,
        title = stringResource(R.string.connect_title),
        subtitle = stringResource(R.string.connect_setting_subtitle),
        trailing = {
            Switch(
                checked = enabled,
                onCheckedChange = ::turn,
                colors = SwitchDefaults.colors(
                    checkedTrackColor = MaterialTheme.colorScheme.primary,
                    checkedBorderColor = MaterialTheme.colorScheme.primary,
                ),
            )
        },
        onClick = { turn(!enabled) },
    )
}

private const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

/**
 * Everything Connect draws over the app: the pairing prompt, which can come at any time, the
 * device picker, and handoff messages. Called once, at the root of the activity.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AndroidConnectOverlay() {
    val context = LocalContext.current
    val state by AndroidConnect.state.collectAsState()
    val pickerOpen by AndroidConnect.pickerOpen.collectAsState()
    val message by AndroidConnect.messages.collectAsState()
    LaunchedEffect(message) {
        message?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            AndroidConnect.messages.value = null
        }
    }
    if (pickerOpen) {
        ModalBottomSheet(
            onDismissRequest = { AndroidConnect.pickerOpen.value = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .navigationBarsPadding()
                    .padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(stringResource(R.string.connect_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                ConnectPicker(onHandedOff = { AndroidConnect.pickerOpen.value = false })
            }
        }
    }
    val prompt = state.pairing ?: return
    AlertDialog(
        onDismissRequest = { if (prompt.incoming) AndroidConnect.answerPairing(false) else AndroidConnect.cancelPairing() },
        title = {
            Text(
                if (prompt.incoming) {
                    stringResource(R.string.connect_pair_incoming, prompt.peerName)
                } else {
                    stringResource(R.string.connect_pair_outgoing, prompt.peerName)
                },
            )
        },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Text(
                    prompt.code.chunked(3).joinToString(" "),
                    fontSize = 40.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 4.sp,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    if (prompt.incoming) {
                        stringResource(R.string.connect_pair_incoming_hint)
                    } else {
                        stringResource(R.string.connect_pair_outgoing_hint, prompt.peerName)
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            if (prompt.incoming) {
                TextButton(onClick = { AndroidConnect.answerPairing(true) }) { Text(stringResource(R.string.connect_accept)) }
            }
        },
        dismissButton = {
            TextButton(onClick = {
                if (prompt.incoming) AndroidConnect.answerPairing(false) else AndroidConnect.cancelPairing()
            }) {
                Text(stringResource(if (prompt.incoming) R.string.connect_decline else R.string.cancel))
            }
        },
    )
}

@Composable
private fun ConnectPicker(onHandedOff: () -> Unit) {
    val enabled by AndroidConnect.enabled.collectAsState()
    val state by AndroidConnect.state.collectAsState()
    if (!enabled) {
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.connect_turn_on))
                Text(stringResource(R.string.connect_setting_subtitle), style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = false, onCheckedChange = { AndroidConnect.setEnabled(it) })
        }
        return
    }
    val remote = state.remotePlaying
    DeviceRow(
        icon = Icons.Rounded.PhoneAndroid,
        name = stringResource(R.string.connect_this_device),
        status = remote?.let { stringResource(R.string.connect_bring_here, it.name) }
            ?: stringResource(R.string.connect_playing_here),
        chosen = remote == null,
        busy = remote != null && state.handoffPeer == remote.id,
    ) {
        if (remote != null) {
            AndroidConnect.takeFrom(remote.id)
            onHandedOff()
        }
    }
    if (state.error != null && !state.running) {
        Text(stringResource(R.string.connect_start_failed), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    val visible = state.devices.filter { it.online || it.paired }
    if (visible.isEmpty()) {
        Text(
            stringResource(R.string.connect_searching),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(vertical = 8.dp),
        )
    }
    visible.forEach { device ->
        DeviceRow(
            icon = if (device.platform == ConnectPlatform.ANDROID) Icons.Rounded.PhoneAndroid else Icons.Rounded.Computer,
            name = device.name,
            status = deviceStatus(device),
            chosen = device.isPlaying,
            busy = device.connecting || state.handoffPeer == device.id,
            enabled = device.online,
            trailing = if (device.paired) {
                {
                    TextButton(onClick = { AndroidConnect.forget(device.id) }) {
                        Text(stringResource(R.string.connect_forget), fontSize = 12.sp)
                    }
                }
            } else {
                null
            },
        ) {
            if (!device.isPlaying) {
                AndroidConnect.sendTo(device.id)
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
        !device.online -> stringResource(R.string.connect_offline)
        device.isPlaying && track != null -> listOf(track.title, track.artist).filter { it.isNotBlank() }.joinToString(" · ")
        device.connected && track != null -> stringResource(R.string.connect_paused, track.title)
        device.paired -> stringResource(R.string.connect_tap_to_play)
        else -> stringResource(R.string.connect_tap_to_pair)
    }
}

@Composable
private fun DeviceRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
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
            .clickable(enabled = enabled && !busy, onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(22.dp))
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(status, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing?.invoke()
        when {
            busy -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            chosen -> Icon(Icons.Rounded.Check, null, Modifier.size(20.dp))
        }
    }
}

@Composable
private fun RemoteControls(device: ConnectDevice) {
    val duration = device.playback?.track?.durationMs ?: 0L
    var position by remember(device.id) { mutableLongStateOf(AndroidConnect.positionOf(device)) }
    var dragging by remember(device.id) { mutableStateOf<Float?>(null) }
    LaunchedEffect(device) {
        while (true) {
            position = AndroidConnect.positionOf(device)
            delay(500)
        }
    }
    Column(Modifier.fillMaxWidth()) {
        if (duration > 0) {
            Slider(
                value = dragging ?: (position.toFloat() / duration).coerceIn(0f, 1f),
                onValueChange = { dragging = it },
                onValueChangeFinished = {
                    dragging?.let { AndroidConnect.control(device.id, ConnectAction.SEEK, (it * duration).toLong()) }
                    dragging = null
                },
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { AndroidConnect.control(device.id, ConnectAction.PREVIOUS) }) {
                Icon(Icons.Rounded.SkipPrevious, stringResource(R.string.lock_screen_previous))
            }
            val playing = device.playback?.isPlaying == true
            IconButton(onClick = { AndroidConnect.control(device.id, if (playing) ConnectAction.PAUSE else ConnectAction.PLAY) }) {
                Icon(
                    if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    stringResource(if (playing) R.string.pause else R.string.play),
                    Modifier.size(32.dp),
                )
            }
            IconButton(onClick = { AndroidConnect.control(device.id, ConnectAction.NEXT) }) {
                Icon(Icons.Rounded.SkipNext, stringResource(R.string.lock_screen_next))
            }
        }
    }
}
