package com.music.laya.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.music.laya.data.sources.lossless.LosslessProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.GraphicsEnvironment
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * "Report a problem": what a bug report on the fork keeps having to ask for — version, OS, GPU, display scaling,
 * how the window is drawn, the lossless sessions' state and the end of the log — gathered in one place.
 *
 * Nothing leaves the machine by itself. The listener sees the whole report first; copying puts it on the
 * clipboard, and the GitHub button opens a new issue with only the system part filled in, the log being theirs
 * to paste. Tokens, signed query strings and the home folder are taken out of the log before it is shown.
 */
internal object DesktopProblemReport {

    private const val LOG_LINES = 150

    /** The system part: short enough to put in an issue link. */
    fun systemInfo(): String = buildString {
        appendLine("- Laya: ${System.getProperty("laya.version") ?: "dev"} (desktop)")
        appendLine("- OS: ${System.getProperty("os.name")} ${System.getProperty("os.version")} (${System.getProperty("os.arch")})")
        appendLine("- Java: ${System.getProperty("java.runtime.version") ?: System.getProperty("java.version")} ${System.getProperty("java.vendor").orEmpty()}")
        appendLine("- Language: ${DesktopStrings.resolvedTag()}")
        val render = DesktopRenderSetting
        appendLine(
            "- Rendering: setting ${render.startedWith.key}, drawing with ${render.actual ?: "unknown"}" +
                (render.overriddenBy?.let { ", forced by environment to $it" } ?: ""),
        )
        render.renderInfo?.lineSequence()?.map(String::trim)?.filter(String::isNotEmpty)?.take(4)?.forEach {
            appendLine("  - $it")
        }
        gpus().takeIf { it.isNotEmpty() }?.let { appendLine("- GPU: ${it.joinToString("; ")}") }
        appendLine("- Displays: ${displays()}")
        appendLine("- App VPN: " + if (DesktopNetwork.vpnActive) "on" else "off")
        appendLine(
            "- Lossless: " + LosslessProvider.all.joinToString(", ") { provider ->
                val session = provider.session
                provider.label + " " + when {
                    session.verified.value -> "verified"
                    session.expired.value -> "expired"
                    else -> "off"
                }
            },
        )
    }.trimEnd()

    /** The end of the log, cleaned of anything that would let someone use the listener's sessions. */
    fun recentLog(): String {
        val file = DesktopTrackLog.path ?: return "(no log)"
        val lines = runCatching { Files.readAllLines(file) }.getOrElse { return "(log unreadable: ${it.message})" }
        return redact(lines.takeLast(LOG_LINES).joinToString("\n"), System.getProperty("user.home"))
    }

    fun full(): String = buildString {
        appendLine("### System")
        appendLine(systemInfo())
        appendLine()
        appendLine("### Recent log")
        appendLine("```")
        appendLine(recentLog())
        appendLine("```")
    }

    /** A new issue on the fork with the system part filled in; the log is pasted by hand. */
    fun issueUrl(): String {
        val body = buildString {
            appendLine("<!-- What happened, and what did you expect? -->")
            appendLine()
            appendLine()
            appendLine("### System")
            appendLine(systemInfo())
            appendLine()
            appendLine("### Recent log")
            appendLine("<!-- Laya copied the full report, log included: paste it here, or delete this section. -->")
        }
        return "https://github.com/${DesktopUpdateChecker.releasesRepo}/issues/new?body=" + URLEncoder.encode(body, StandardCharsets.UTF_8)
    }

    private val secretPair = Regex(
        """(?i)\b(token|secret|session_secret|signature|sig|key|auth|authorization|cookie|password|pot)(["']?\s*[:=]\s*["']?)[^\s"'&,}]+""",
    )
    private val bearer = Regex("""(?i)\bbearer\s+[A-Za-z0-9._~+/=-]+""")
    private val query = Regex("""(https?://[^\s?#"']+)\?[^\s"']*""")

    internal fun redact(text: String, home: String?): String {
        var out = text
        out = query.replace(out) { "${it.groupValues[1]}?…" }
        out = bearer.replace(out, "Bearer …")
        out = secretPair.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}…" }
        if (!home.isNullOrBlank()) {
            out = out.replace(home, "~").replace(home.replace('\\', '/'), "~")
        }
        return out
    }

    private fun displays(): String = runCatching {
        val screens = GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices
        "${screens.size} — " + screens.joinToString(", ") { device ->
            val config = device.defaultConfiguration
            val scale = (config.defaultTransform.scaleX * 100).toInt()
            val mode = device.displayMode
            "${mode.width}x${mode.height} @$scale%" + (mode.refreshRate.takeIf { it > 0 }?.let { " ${it}Hz" } ?: "")
        }
    }.getOrElse { "unknown (${it.message})" }

    private fun gpus(): List<String> {
        val command = when {
            DesktopPlatform.isWindows -> listOf(
                "powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                "Get-CimInstance Win32_VideoController | ForEach-Object { \$_.Name + ' (driver ' + \$_.DriverVersion + ')' }",
            )
            DesktopPlatform.isMac -> listOf("/usr/sbin/system_profiler", "SPDisplaysDataType")
            else -> return emptyList()
        }
        return runCatching {
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            if (!process.waitFor(8, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return emptyList()
            }
            val lines = process.inputStream.bufferedReader().readLines().map(String::trim).filter(String::isNotEmpty)
            if (!DesktopPlatform.isMac) lines
            // "Chipset Model: Apple M2", with its "Metal Support: Metal 3" line where there is one.
            else lines.filter { it.startsWith("Chipset Model:") || it.startsWith("Metal Support:") || it.startsWith("Metal Family:") }
                .map { it.substringAfter(':').trim() }
        }.getOrDefault(emptyList())
    }
}

@Composable
internal fun DesktopProblemReportDialog(onDismiss: () -> Unit) {
    val report by produceState<String?>(null) {
        value = withContext(Dispatchers.IO) { DesktopProblemReport.full() }
    }
    var copied by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(DesktopStrings["d_report_problem", "Report a problem"]) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    DesktopStrings[
                        "d_report_problem_body",
                        "This is everything the report contains. Nothing is sent until you paste it somewhere yourself.",
                    ],
                    color = DesktopSecondary,
                    style = MaterialTheme.typography.bodySmall,
                )
                SelectionContainer {
                    Text(
                        report ?: DesktopStrings["d_report_problem_collecting", "Collecting…"],
                        modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                    )
                }
                if (copied) {
                    Text(
                        DesktopStrings["d_report_problem_copied", "Copied. Paste it into the issue."],
                        color = DesktopAccent,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(DesktopStrings["close", "Close"]) }
        },
        confirmButton = {
            Row {
                TextButton(
                    onClick = { report?.let { copied = DesktopExternalLinks.copy(it).isSuccess } },
                    enabled = report != null,
                ) { Text(DesktopStrings["d_report_problem_copy", "Copy"]) }
                TextButton(
                    onClick = {
                        report?.let { copied = DesktopExternalLinks.copy(it).isSuccess }
                        DesktopExternalLinks.open(DesktopProblemReport.issueUrl())
                    },
                    enabled = report != null,
                ) { Text(DesktopStrings["d_report_problem_open_issue", "Copy and open GitHub issue"]) }
            }
        },
    )
}
