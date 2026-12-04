package com.music.laya.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * One update check, from launch or from Settings' "Check for updates", and where it has got to.
 *
 * The launch check used to run silently: with automatic updates on, it downloaded the installer
 * (some 340 MB) before saying anything, so for minutes nothing showed that an update had been
 * found, and a check that failed left no trace at all. Each step is now a [Status] the Settings
 * row shows, and each outcome goes to the log.
 */
internal object DesktopUpdateFlow {

    sealed interface Status {
        data object Idle : Status
        data object Checking : Status
        data object UpToDate : Status
        data class Downloading(val version: String) : Status
        /** Found, and to be installed by hand: no in-place target, automatic updates off, or the download failed. */
        data class Available(val update: DesktopUpdateChecker.UpdateInfo) : Status
        /** Downloaded and verified; installs on restart. */
        data class Ready(val ready: DesktopUpdater.Ready) : Status
        data class Failed(val message: String) : Status
    }

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status.asStateFlow()

    private val _offers = MutableSharedFlow<Status>(extraBufferCapacity = 4)

    /** A found or downloaded update to put to the listener, each time one is found or asked for again. */
    val offers: SharedFlow<Status> = _offers

    private fun finish(status: Status) {
        _status.value = status
        if (status is Status.Ready || status is Status.Available) _offers.tryEmit(status)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var running: Job? = null

    /** Starts a check unless one is under way. [byHand]: asked for in Settings rather than at launch. */
    fun start(byHand: Boolean) {
        if (running?.isActive == true) return
        // An update already downloaded stays offered; asking again only repeats the download.
        (_status.value as? Status.Ready)?.let { _offers.tryEmit(it); return }
        running = scope.launch { run(byHand) }
    }

    private suspend fun run(byHand: Boolean) {
        _status.value = Status.Checking
        val result = DesktopUpdateChecker.checkResult()
        val update = result.getOrElse { failure ->
            val message = failure.message ?: failure.toString()
            DesktopTrackLog.log("update: check failed: $message")
            _status.value = Status.Failed(message)
            return
        }
        if (update == null) {
            DesktopTrackLog.log("update: ${DesktopUpdateChecker.currentVersion} is the newest" + if (byHand) " (checked by hand)" else "")
            _status.value = Status.UpToDate
            return
        }
        DesktopTrackLog.log("update: ${update.version} is available (running ${DesktopUpdateChecker.currentVersion})")
        // Checking by hand is asking for it, so it downloads even with automatic updates off.
        if ((DesktopUpdater.automatic.value || byHand) && DesktopUpdater.target() != null) {
            _status.value = Status.Downloading(update.version)
            DesktopTrackLog.log("update: downloading ${update.version}")
            val ready = DesktopUpdater.download(update)
            if (ready != null) {
                DesktopTrackLog.log("update: ${update.version} downloaded and verified; installs on restart")
                finish(Status.Ready(ready))
                return
            }
            DesktopTrackLog.log("update: could not download ${update.version}; offering the installer instead")
        }
        finish(Status.Available(update))
    }

    /** What the Settings row says under its title. */
    fun describe(status: Status): String = when (status) {
        Status.Idle -> DesktopStrings.format("d_update_check_idle", DesktopUpdateChecker.currentVersion, fallback = "Running %1\$s")
        Status.Checking -> DesktopStrings["d_update_checking", "Checking…"]
        Status.UpToDate -> DesktopStrings.format("d_update_up_to_date", DesktopUpdateChecker.currentVersion, fallback = "%1\$s is the newest version")
        is Status.Downloading -> DesktopStrings.format("d_update_downloading", status.version, fallback = "Downloading %1\$s…")
        is Status.Available -> DesktopStrings.format("d_update_found", status.update.version, fallback = "%1\$s is available")
        is Status.Ready -> DesktopStrings.format("d_update_downloaded", status.ready.version, fallback = "%1\$s is downloaded; restart to install")
        is Status.Failed -> DesktopStrings.format("d_update_check_failed", status.message, fallback = "Could not check: %1\$s")
    }
}
