package com.music.laya.desktop

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import java.io.File
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings for the VPN: import a WireGuard `.conf`, choose whether it covers sign-in only or the whole app,
 * switch it on, test it, remove it.
 *
 * See [DesktopVpn] for what the tunnel is.
 */
@Composable
internal fun DesktopVpnDialog(onDismiss: () -> Unit) {
    var enabled by remember { mutableStateOf(DesktopVpn.enabled) }
    var saved by remember { mutableStateOf(DesktopVpn.hasProfile()) }
    var scope by remember { mutableStateOf(DesktopVpn.scope) }
    var message by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val coroutines = rememberCoroutineScope()

    fun report(text: String, error: Boolean) {
        message = text
        failed = error
    }

    fun importProfile() {
        val chooser = JFileChooser(File(System.getProperty("user.home")))
        chooser.dialogTitle = vpnText("WireGuard 설정 파일 선택", "Choose a WireGuard configuration")
        chooser.fileFilter = FileNameExtensionFilter(
            vpnText("WireGuard 설정 (*.conf)", "WireGuard configuration (*.conf)"),
            "conf",
        )
        if (chooser.showOpenDialog(null) != JFileChooser.APPROVE_OPTION) return
        val file = chooser.selectedFile ?: return
        if (file.length() > 64 * 1024) {
            report(vpnText("설정 파일이 너무 큽니다.", "That file is too large."), true)
            return
        }
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        if (text == null) {
            report(vpnText("파일을 읽지 못했습니다.", "The file could not be read."), true)
            return
        }
        val problem = DesktopVpn.problemWith(text)
        if (problem != null) {
            report(problem, true)
            return
        }
        val failure = runCatching { DesktopVpn.saveProfile(text) }.exceptionOrNull()
        if (failure != null) {
            report(failure.message ?: failure.toString(), true)
            return
        }
        saved = true
        report(
            vpnText(
                "설정을 저장했습니다. '연결 시험'으로 확인해 보세요.",
                "Saved. Use \"Test connection\" to check it.",
            ),
            false,
        )
    }

    fun testConnection() {
        busy = true
        report(vpnText("연결하는 중입니다...", "Connecting..."), false)
        coroutines.launch {
            val result = withContext(Dispatchers.IO) { DesktopVpn.test() }
            busy = false
            result.fold(
                onSuccess = { report(it, false) },
                onFailure = { report(it.message ?: vpnText("연결하지 못했습니다.", "Could not connect."), true) },
            )
        }
    }

    fun removeProfile() {
        DesktopVpn.clearProfile()
        saved = false
        enabled = false
        report(vpnText("저장된 설정을 지웠습니다.", "The saved configuration was removed."), false)
    }

    DesktopDialogPanel(onDismiss = onDismiss, maxWidth = 460) {
        Column(Modifier.fillMaxWidth().padding(horizontal = panelInset(20.dp), vertical = 18.dp)) {
            Text(
                vpnText("VPN (WireGuard)", "VPN (WireGuard)"),
                style = MaterialTheme.typography.titleLarge,
                color = Color.White,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                vpnText(
                    "Laya의 통신을 WireGuard 터널로 보냅니다. 이 컴퓨터의 다른 프로그램은 영향을 받지 않습니다.",
                    "Sends Laya's own traffic through a WireGuard tunnel. Other programs on this computer are " +
                        "not affected.",
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = DesktopSecondary,
            )
            Spacer(Modifier.height(12.dp))

            ScopeOption(
                selected = scope == DesktopVpn.Scope.LOGIN,
                title = vpnText("로그인할 때만", "Sign-in only"),
                detail = vpnText(
                    "로그인 창이 열려 있는 동안에만 사용합니다. 나머지는 직접 연결됩니다.",
                    "Used only while the sign-in window is open. Everything else connects directly.",
                ),
            ) {
                scope = DesktopVpn.Scope.LOGIN
                DesktopVpn.scope = DesktopVpn.Scope.LOGIN
                report(restartNote(), false)
            }
            ScopeOption(
                selected = scope == DesktopVpn.Scope.ALL,
                title = vpnText("앱 전체", "Whole app"),
                detail = vpnText(
                    "목록, 재생, 다운로드까지 Laya의 모든 통신을 터널로 보냅니다. 적용하려면 Laya를 다시 시작해야 합니다.",
                    "Every Laya connection (browsing, playback, downloads) goes through the tunnel. Takes " +
                        "effect after Laya restarts.",
                ),
            ) {
                scope = DesktopVpn.Scope.ALL
                DesktopVpn.scope = DesktopVpn.Scope.ALL
                report(restartNote(), false)
            }
            Spacer(Modifier.height(12.dp))

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        vpnText("VPN 사용", "Use the VPN"),
                        style = MaterialTheme.typography.bodyLarge,
                        color = Color.White,
                    )
                    Text(
                        if (saved) {
                            vpnText("WireGuard 설정이 저장되어 있습니다.", "A WireGuard configuration is saved.")
                        } else {
                            vpnText("먼저 설정 파일(.conf)을 가져오세요.", "Import a .conf file first.")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = DesktopSecondary,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = enabled && saved,
                    enabled = saved && !busy,
                    onCheckedChange = {
                        enabled = it
                        DesktopVpn.enabled = it
                        report(restartNote(), false)
                    },
                )
            }

            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(enabled = !busy, onClick = ::importProfile) {
                    Text(vpnText(".conf 가져오기", "Import .conf"))
                }
                TextButton(enabled = saved && !busy && !DesktopVpn.appWideRunning, onClick = ::testConnection) {
                    Text(vpnText("연결 시험", "Test connection"))
                }
                TextButton(enabled = saved && !busy, onClick = ::removeProfile) {
                    Text(vpnText("설정 지우기", "Remove"))
                }
            }

            // The whole-app tunnel is started when Laya launches, so what is running can differ from the setting.
            DesktopVpn.appWideError?.let {
                Spacer(Modifier.height(8.dp))
                Text(
                    vpnText("앱 전체 VPN을 시작하지 못해 통신을 차단했습니다: $it", "The whole-app VPN could not start, so connections are blocked: $it"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFFFF6B6B),
                )
            }
            if (DesktopVpn.appWideRunning) {
                Spacer(Modifier.height(8.dp))
                Text(
                    vpnText(
                        "앱 전체 VPN이 연결되어 있습니다. 이 상태에서는 연결 시험을 쓸 수 없습니다.",
                        "The whole-app VPN is running. Connection testing is unavailable while it is.",
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFF8BD17C),
                )
            }

            message?.let {
                Spacer(Modifier.height(8.dp))
                Text(
                    it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (failed) Color(0xFFFF6B6B) else Color(0xFF8BD17C),
                )
            }

            Spacer(Modifier.height(16.dp))
            Text(
                vpnText(
                    "참고: 터널이 켜져 있는 동안(로그인 때만이면 로그인 창이 열려 있는 동안, 앱 전체이면 Laya가 실행되는 동안) 이 컴퓨터 안의 127.0.0.1 주소에서 터널이 열려 있고, 이 컴퓨터의 다른 프로그램도 그 주소를 통해 터널을 사용할 수 있습니다. 같은 로컬 네트워크 주소와 http 연결은 터널을 거치지 않습니다. WireGuard 개인 키는 이 컴퓨터의 앱 설정에 저장됩니다.",
                    "Note: while the tunnel is up (the sign-in window's lifetime, or as long as Laya runs for " +
                        "the whole app) it listens on 127.0.0.1 on this computer, and other programs here could " +
                        "use it. Local-network addresses and plain http connections do not go through it. The " +
                        "WireGuard private key is kept in this app's settings on this computer.",
                ),
                style = MaterialTheme.typography.bodySmall,
                color = DesktopSecondary,
            )
        }
    }
}

/** What a change to the VPN settings needs: the whole-app tunnel only starts with Laya. */
private fun restartNote(): String {
    val wanted = DesktopVpn.enabled && DesktopVpn.scope == DesktopVpn.Scope.ALL && DesktopVpn.hasProfile()
    return when {
        wanted && !DesktopVpn.appWideRunning -> vpnText(
            "설정을 저장했습니다. Laya를 다시 시작하면 앱 전체에 적용됩니다.",
            "Saved. The whole-app VPN starts the next time Laya starts.",
        )
        !wanted && DesktopVpn.appWideRunning -> vpnText(
            "설정을 저장했습니다. Laya를 다시 시작하면 앱 전체 VPN이 꺼집니다.",
            "Saved. The whole-app VPN stops the next time Laya starts.",
        )
        else -> vpnText("설정을 저장했습니다.", "Saved.")
    }
}

@Composable
private fun ScopeOption(selected: Boolean, title: String, detail: String, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onSelect).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = Color.White)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = DesktopSecondary)
        }
    }
}
