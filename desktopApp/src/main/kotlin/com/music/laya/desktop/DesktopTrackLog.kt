package com.music.laya.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** The few lines a resolve has to say about itself. */
internal object DesktopTrackLog {

    // The date too: one file holds many days.
    private val clock = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")

    /** `$XDG_STATE_HOME/laya/desktop.log`, or the usual default under $HOME. */
    private val file: Path? by lazy {
        runCatching {
            val state = System.getenv("XDG_STATE_HOME")?.takeIf { it.isNotBlank() }
                ?: "${System.getProperty("user.home")}/.local/state"
            val directory = Path.of(state, "laya")
            Files.createDirectories(directory)
            directory.resolve("desktop.log").also(::rotate)
        }.getOrNull()
    }

    /** Past [MAX_BYTES] the log starts over, the previous one kept beside it as `desktop.log.1`. */
    internal fun rotate(log: Path) {
        runCatching {
            if (Files.isRegularFile(log) && Files.size(log) > MAX_BYTES) {
                Files.move(log, log.resolveSibling("${log.fileName}.1"), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    private const val MAX_BYTES = 5L * 1024 * 1024

    /** For the problem report, which reads the end of it. */
    val path: Path? get() = file

    fun log(line: String) {
        val stamped = "${LocalDateTime.now().format(clock)}  $line"
        println("Laya: $stamped")
        val target = file ?: return
        runCatching {
            Files.writeString(
                target,
                stamped + System.lineSeparator(),
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND,
            )
        }
    }
}
