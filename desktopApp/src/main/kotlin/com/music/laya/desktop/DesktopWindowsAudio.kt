package com.music.laya.desktop

/**
 * Windows' shared-mode WASAPI output.
 *
 * Java Sound's DirectSound bridge can claim that a USB endpoint accepts ordinary PCM and then
 * either reject the line or render silence when the Windows mix format is unusually high (for
 * example 384 kHz, 32-bit float). WASAPI shared mode accepts the decoder's normal rate and asks
 * the Windows audio engine to convert it to the endpoint's native mix format.
 */
internal object DesktopWindowsAudio {

    private val available: Boolean by lazy {
        DesktopPlatform.isWindows &&
            runCatching { DesktopAnalysisRuntime.loadNative(LIBRARY) }
                .onFailure { DesktopTrackLog.log("native Windows audio unavailable: ${it.message}") }
                .isSuccess
    }

    private const val KEY_EXCLUSIVE = "wasapi_exclusive"

    private val _exclusiveWanted = kotlinx.coroutines.flow.MutableStateFlow(
        runCatching { DesktopPersistence().boolean(KEY_EXCLUSIVE, false) }.getOrDefault(false),
    )

    /**
     * Settings → Audio's exclusive mode: Laya takes the device for itself, so the samples skip the
     * Windows mixer, resampler and volume. Asked for at the next open; [exclusive] says whether the
     * device actually granted it.
     */
    val exclusiveWanted: kotlinx.coroutines.flow.StateFlow<Boolean> = _exclusiveWanted

    fun setExclusiveWanted(on: Boolean) {
        DesktopPersistence().saveBoolean(KEY_EXCLUSIVE, on)
        _exclusiveWanted.value = on
    }

    /** Whether the stream open now is exclusive. */
    val exclusive: Boolean get() = available && nativeIsExclusive()

    /** The integer bit depth an exclusive stream reaches the device at; 0 when shared. */
    val exclusiveBits: Int get() = if (available) nativeExclusiveBits() else 0

    /** Why the last open did not get what it asked for, when it says. */
    val lastError: String get() = if (available) nativeLastError() else ""

    fun open(device: String, format: DesktopPcmFormat): Result<Int> = runCatching {
        check(available) { "native Windows audio is unavailable" }
        nativeSetExclusive(_exclusiveWanted.value)
        val bytes = nativeOpen(
            device,
            format.sampleRate,
            format.channels,
            format.bytesPerSample,
            format.isFloat,
        )
        check(bytes > 0) { nativeLastError().ifBlank { "WASAPI could not open the audio endpoint" } }
        bytes
    }

    fun write(samples: FloatArray, count: Int, gain: Float): Int =
        if (available) nativeWrite(samples, count, gain) else 0

    fun framesPlayed(): Long = if (available) nativeFramesPlayed() else 0L

    fun pause() {
        if (available) nativePause()
    }

    fun resume() {
        if (available) nativeResume()
    }

    fun flush() {
        if (available) nativeFlush()
    }

    fun drain() {
        if (available) nativeDrain()
    }

    fun close() {
        if (available) nativeClose()
    }

    fun deviceName(): String? =
        if (available) nativeDeviceName().takeIf(String::isNotBlank) else null

    /**
     * The active render endpoints, keyed by their endpoint id; null when the native library is
     * missing, so the caller can fall back to Java Sound's mixers.
     */
    fun devices(): List<DesktopAudioDevice>? {
        if (!available) return null
        return runCatching {
            nativeDevices().toList().chunked(2).map { (id, name) -> DesktopAudioDevice(id, name.ifBlank { id }, "") }
        }.getOrNull()
    }

    /** Called from the native side when an endpoint is added, removed, enabled or disabled. */
    @JvmStatic
    fun onDevicesChanged() = DesktopAudioDevices.systemChanged()

    @JvmStatic private external fun nativeOpen(
        device: String,
        sampleRate: Int,
        channels: Int,
        bytesPerSample: Int,
        floatingPoint: Boolean,
    ): Int

    @JvmStatic private external fun nativeDevices(): Array<String>
    @JvmStatic private external fun nativeWrite(samples: FloatArray, count: Int, gain: Float): Int
    @JvmStatic private external fun nativeFramesPlayed(): Long
    @JvmStatic private external fun nativePause()
    @JvmStatic private external fun nativeResume()
    @JvmStatic private external fun nativeFlush()
    @JvmStatic private external fun nativeDrain()
    @JvmStatic private external fun nativeClose()
    @JvmStatic private external fun nativeDeviceName(): String
    @JvmStatic private external fun nativeLastError(): String
    @JvmStatic private external fun nativeSetExclusive(on: Boolean)
    @JvmStatic private external fun nativeIsExclusive(): Boolean
    @JvmStatic private external fun nativeExclusiveBits(): Int

    private const val LIBRARY = "laya_window"
}
