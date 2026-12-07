package com.music.laya.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.music.laya.data.sources.lossless.LosslessStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Tidal and Qobuz sources a lost session switched off, to verify again and switch back on — the
 * desktop's half of the 04pril/Laya fork's `LosslessSource.pendingReverify` (#72). The fork keeps
 * source rows in the shared registry; the desktop keeps its own, so the kinds are remembered here,
 * under the same key, in the same store the sessions are kept in (preferences on macOS).
 */
internal object DesktopLosslessReverify {
    private const val KEY = "lossless_reverify_pending"
    private val kinds = listOf(DesktopSourceKind.TIDAL, DesktopSourceKind.QOBUZ)

    private val _pending = MutableStateFlow<List<DesktopSourceKind>>(emptyList())
    /** The kinds waiting to be verified again, Tidal first. */
    val pending: StateFlow<List<DesktopSourceKind>> get() = _pending

    /** Reads what an earlier run left; call once [LosslessStore] is wired. */
    fun load() {
        _pending.value = decode(LosslessStore.read(KEY))
    }

    /** [kind]'s source was switched off because its session was lost. */
    fun mark(kind: DesktopSourceKind) = save(_pending.value + kind)

    /** Not asked again for [kind], whether it was verified or put off. */
    fun clear(kind: DesktopSourceKind) = save(_pending.value - kind)

    private fun save(next: List<DesktopSourceKind>) {
        val ordered = kinds.filter { it in next }
        _pending.value = ordered
        LosslessStore.write(KEY, encode(ordered))
    }

    internal fun encode(pending: List<DesktopSourceKind>): String? =
        pending.takeIf { it.isNotEmpty() }?.joinToString(",") { it.name }

    internal fun decode(raw: String?): List<DesktopSourceKind> {
        val names = raw?.split(',')?.map(String::trim)?.toSet().orEmpty()
        return kinds.filter { it.name in names }
    }
}


/**
 * A strip across the top of the window, not a dialog: a session that ran out while Laya was closed used to
 * stop everything at start with a box that had to be answered first. The music plays meanwhile — from YouTube
 * until the source is back — and the strip offers the browser check the Sources page does. Once verified the
 * caller switches the source back on and drops the strip; [onLater] keeps it off and stops asking.
 */
@Composable
internal fun DesktopLosslessReverifyBanner(
    kind: DesktopSourceKind,
    onLater: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var job by remember(kind) { mutableStateOf<Job?>(null) }
    var error by remember(kind) { mutableStateOf<String?>(null) }
    fun start() {
        job?.cancel()
        error = null
        DesktopLossless.provider(kind).session.forget()
        job = scope.launch {
            runCatching { DesktopLossless.verify(kind) }
                .onSuccess { job = null }
                .onFailure {
                    if (it !is kotlinx.coroutines.CancellationException) {
                        DesktopTrackLog.log("${kind.label}: verification failed: ${it.message}")
                        error = it.message?.takeIf { message -> message.contains(' ') }
                            ?: DesktopStrings["lossless_verify_failed", "Verification failed"]
                        job = null
                    }
                }
        }
    }
    val running = job != null
    Row(
        modifier = modifier
            .widthIn(max = 720.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF2A2A2E).copy(alpha = 0.96f))
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f, fill = false)) {
            Text(
                DesktopStrings.format("d_lossless_reverify_title", kind.label, fallback = "%1\$s session ended"),
                color = Color.White,
                fontWeight = FontWeight.Medium,
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                error ?: if (running) {
                    // As on the Sources page: Laya's own check window on macOS 14+, the browser otherwise.
                    if (DesktopWebCheck.supported) {
                        DesktopStrings["lossless_verify_window_hint", "Complete the Cloudflare check in the window Laya opened. Laya finishes by itself."]
                    } else {
                        DesktopStrings["lossless_verify_browser_hint", "Complete the Cloudflare check in your browser. Laya finishes by itself."]
                    }
                } else {
                    DesktopStrings.format(
                        "d_lossless_reverify_banner", kind.label,
                        fallback = "Playing from other sources until %1\$s is verified again",
                    )
                },
                color = if (error != null) MaterialTheme.colorScheme.error else DesktopSecondary,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (!running) {
            TextButton(onClick = ::start) {
                Text(DesktopStrings["d_lossless_reverify_verify", "Verify again"], color = DesktopAccent)
            }
        }
        TextButton(onClick = {
            job?.cancel()
            job = null
            if (!running) onLater()
        }) {
            Text(
                if (running) DesktopStrings["cancel", "Cancel"] else DesktopStrings["d_lossless_reverify_later", "Later"],
                color = DesktopSecondary,
            )
        }
    }
}
