package com.music.laya.desktop

import java.nio.ByteBuffer
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * One Laya at a time.
 *
 * Two copies each started their own WireGuard tunnel on the same key, and the server followed
 * whichever spoke last, so both lost their connection by turns (YouTube Music pages loading for
 * ever), and both renewed the same Tidal/Qobuz session. The first copy holds a lock file and
 * listens on a Unix domain socket beside it; a second one asks it to show its window and exits before
 * touching the network, the VPN or any stored session.
 */
internal object DesktopSingleInstance {

    private const val LOCK_FILE = "instance.lock"
    private const val SOCKET_FILE = "instance.sock"
    private const val SHOW = "show"
    private const val SOCKET_WAIT_MS = 3_000L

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
        // A Unix domain socket beside the lock, not a loopback TCP port: nothing on the network
        // side (the app VPN's route, its leak lint) has to make room for it, and only this user's
        // processes can reach a socket in their own state folder.
        val path = dir.resolve(SOCKET_FILE)
        val server = runCatching {
            Files.deleteIfExists(path) // left by a copy that ended without closing it; the lock is ours now
            ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply { bind(UnixDomainSocketAddress.of(path)) }
        }.getOrElse {
            DesktopTrackLog.log("instance: could not listen for a second launch: ${it.message}")
            return
        }
        Thread({
            while (server.isOpen) {
                val client = runCatching { server.accept() }.getOrNull() ?: continue
                runCatching {
                    client.use { channel ->
                        val line = Channels.newReader(channel, StandardCharsets.UTF_8).buffered().readLine()
                        if (line == SHOW) {
                            DesktopTrackLog.log("instance: a second launch asked for the window")
                            onShowRequested()
                        }
                    }
                }
            }
        }, "Laya-SingleInstance").apply { isDaemon = true }.start()
    }

    private fun askRunningToShow(dir: Path) {
        // The first copy may have taken the lock a moment ago and not yet opened its socket.
        val path = dir.resolve(SOCKET_FILE)
        val deadline = System.currentTimeMillis() + SOCKET_WAIT_MS
        while (!Files.exists(path) && System.currentTimeMillis() < deadline) Thread.sleep(100)
        runCatching {
            SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                channel.connect(UnixDomainSocketAddress.of(path))
                channel.write(ByteBuffer.wrap("$SHOW\n".toByteArray(StandardCharsets.UTF_8)))
            }
        }.onFailure { DesktopTrackLog.log("instance: could not reach the running Laya: ${it.message}") }
        // On Windows a launch could hand its right to come to the front; on macOS the running
        // copy activates itself (DesktopWindowVisibility.show).
    }
}
