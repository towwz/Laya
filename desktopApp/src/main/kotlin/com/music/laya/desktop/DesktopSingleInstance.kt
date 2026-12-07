package com.music.laya.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID

/**
 * One Laya at a time.
 *
 * Two copies each started their own WireGuard tunnel on the same key, and the server followed
 * whichever spoke last, so both lost their connection by turns (YouTube Music pages loading for
 * ever), and both renewed the same Tidal/Qobuz session. The first copy holds a lock file and
 * listens on the loopback interface; a second one asks it to show its window and exits before
 * touching the network, the VPN or any stored session.
 */
internal object DesktopSingleInstance {

    private const val LOCK_FILE = "instance.lock"
    private const val PORT_FILE = "instance.port"
    private const val CONNECT_TIMEOUT_MS = 1_000
    private const val READ_TIMEOUT_MS = 2_000
    private const val PORT_WAIT_MS = 3_000L

    // Held for the life of the process: the OS releases the lock when it ends, however it ends.
    private var channel: FileChannel? = null
    private var lock: FileLock? = null

    /** What a second launch asks for. Set before [claim] returns, so no request is missed. */
    @Volatile
    var onShowRequested: () -> Unit = { DesktopWindowVisibility.show() }

    /** The folder the log is kept in: `$XDG_STATE_HOME/laya`, or `~/.local/state/laya`. */
    private fun directory(): Path? = runCatching {
        val state = System.getenv("XDG_STATE_HOME")?.takeIf { it.isNotBlank() }
            ?: "${System.getProperty("user.home")}/.local/state"
        Path.of(state, "laya").also { Files.createDirectories(it) }
    }.getOrNull()

    /**
     * True when this is the only Laya running, and it now holds the lock. False when another
     * already does: it has been asked to show its window, and this process should end.
     * Anything that goes wrong here lets the launch go ahead rather than refusing to start.
     */
    fun claim(): Boolean {
        val dir = directory() ?: return true
        val opened = runCatching {
            FileChannel.open(dir.resolve(LOCK_FILE), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        }.getOrNull() ?: return true
        val held = runCatching { opened.tryLock() }.getOrNull()
        if (held == null) {
            opened.close()
            DesktopTrackLog.log("instance: Laya is already running; asking it to show its window")
            askRunningToShow(dir)
            return false
        }
        channel = opened
        lock = held
        listen(dir)
        return true
    }

    private fun listen(dir: Path) {
        val server = runCatching { ServerSocket(0, 4, InetAddress.getLoopbackAddress()) }.getOrElse {
            DesktopTrackLog.log("instance: could not listen for a second launch: ${it.message}")
            return
        }
        val token = UUID.randomUUID().toString()
        val pid = ProcessHandle.current().pid()
        runCatching {
            Files.writeString(dir.resolve(PORT_FILE), "${server.localPort} $token $pid", StandardCharsets.UTF_8)
        }.onFailure {
            DesktopTrackLog.log("instance: could not record the port: ${it.message}")
            server.close()
            return
        }
        Thread({
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: continue
                runCatching {
                    client.use { socket ->
                        socket.soTimeout = READ_TIMEOUT_MS
                        val line = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8)).readLine()
                        if (line == "show $token") {
                            DesktopTrackLog.log("instance: a second launch asked for the window")
                            onShowRequested()
                        }
                    }
                }
            }
        }, "Laya-SingleInstance").apply { isDaemon = true }.start()
    }

    private fun askRunningToShow(dir: Path) {
        // The first copy may have taken the lock a moment ago and not yet written its port.
        val deadline = System.currentTimeMillis() + PORT_WAIT_MS
        var record: List<String>? = null
        while (record == null && System.currentTimeMillis() < deadline) {
            record = runCatching { Files.readString(dir.resolve(PORT_FILE)).trim().split(' ') }
                .getOrNull()?.takeIf { it.size == 3 && it[0].toIntOrNull() != null }
            if (record == null) Thread.sleep(100)
        }
        val (port, token, pid) = record ?: run {
            DesktopTrackLog.log("instance: the running Laya left no port to reach it on")
            return
        }
        // This launch came from the user, so Windows lets it hand the right to come to the
        // front to the running copy; without that, toFront() only flashes the taskbar button.
        // On macOS the running copy activates itself (DesktopWindowVisibility.show).
        pid.toIntOrNull()?.let(::allowForeground)
        runCatching {
            // NO_PROXY: the app VPN's route is not installed yet, and this is loopback anyway.
            Socket(Proxy.NO_PROXY).use { socket ->
                socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port.toInt()), CONNECT_TIMEOUT_MS)
                socket.getOutputStream().write("show $token\n".toByteArray(StandardCharsets.UTF_8))
                socket.getOutputStream().flush()
            }
        }.onFailure { DesktopTrackLog.log("instance: could not reach the running Laya: ${it.message}") }
    }

    private interface User32Foreground : Library {
        fun AllowSetForegroundWindow(dwProcessId: Int): Boolean
    }

    private fun allowForeground(pid: Int) {
        if (!DesktopPlatform.isWindows) return
        runCatching {
            Native.load("user32", User32Foreground::class.java).AllowSetForegroundWindow(pid)
        }.onFailure { DesktopTrackLog.log("instance: could not pass foreground rights: ${it.message}") }
    }
}
