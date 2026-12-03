package com.music.laya.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
 * under the same key, in the same store the sessions are kept in.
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
 * Asks to verify [kind] again after its session ran out. Verifying opens the same browser check
 * the Sources page does; once the session is verified the caller switches the source back on and
 * stops showing this. [onLater] keeps it off and stops asking.
 */
@Composable
internal fun DesktopLosslessReverifyDialog(
    kind: DesktopSourceKind,
    onLater: () -> Unit,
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
    AlertDialog(
        onDismissRequest = {},
        title = {
            Text(DesktopStrings.format("d_lossless_reverify_title", kind.label, fallback = "%1\$s session ended"))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (running) {
                        DesktopStrings["lossless_verify_browser_hint", "Complete the Cloudflare check in your browser. Laya finishes by itself."]
                    } else {
                        DesktopStrings.format(
                            "d_lossless_reverify_body", kind.label,
                            fallback = "%1\$s was switched off because its session ended while Laya was closed or could not be renewed. Verify again to switch it back on.",
                        )
                    },
                    color = DesktopSecondary,
                    style = MaterialTheme.typography.bodySmall,
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            if (!running) {
                TextButton(onClick = ::start) { Text(DesktopStrings["d_lossless_reverify_verify", "Verify again"]) }
            }
        },
        dismissButton = {
            TextButton(onClick = {
                job?.cancel()
                job = null
                onLater()
            }) {
                Text(
                    if (running) DesktopStrings["cancel", "Cancel"]
                    else DesktopStrings["d_lossless_reverify_later", "Later"],
                )
            }
        },
    )
}
