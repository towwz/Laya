package com.music.laya.desktop

import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.prefs.Preferences

/**
 * A credential kept in the preferences: sealed with DPAPI for the current Windows user under `<key>_protected`, and
 * in the clear under `<key>` elsewhere. On Windows the preferences are the registry, which backups, exports and any
 * program the user runs can read. A value an earlier build stored in the clear is sealed the first time it is read.
 */
internal object DesktopSealedPreference {

    fun read(preferences: Preferences, key: String, windows: Boolean = DesktopPlatform.isWindows): String? {
        DesktopPreferenceChunks.read(preferences, sealedKey(key))?.let { sealed ->
            return runCatching { Base64.getDecoder().decode(sealed) }.getOrNull()
                ?.let(DesktopWindowsCrypto::unprotect)
                ?.toString(StandardCharsets.UTF_8)
                ?.takeIf { it.isNotBlank() }
        }
        val plain = DesktopPreferenceChunks.read(preferences, key)?.takeIf { it.isNotBlank() } ?: return null
        if (windows) write(preferences, key, plain, windows)
        return plain
    }

    /** False when Windows could not seal [value]; nothing is stored then, rather than storing it in the clear. */
    fun write(preferences: Preferences, key: String, value: String, windows: Boolean = DesktopPlatform.isWindows): Boolean {
        if (!windows) {
            DesktopPreferenceChunks.write(preferences, key, value)
            return true
        }
        val sealed = DesktopWindowsCrypto.protect(value.toByteArray(StandardCharsets.UTF_8)) ?: return false
        DesktopPreferenceChunks.write(preferences, sealedKey(key), Base64.getEncoder().encodeToString(sealed))
        DesktopPreferenceChunks.remove(preferences, key)
        return true
    }

    fun remove(preferences: Preferences, key: String) {
        DesktopPreferenceChunks.remove(preferences, sealedKey(key))
        DesktopPreferenceChunks.remove(preferences, key)
    }

    private fun sealedKey(key: String) = "${key}_protected"
}
