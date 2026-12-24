package com.music.laya.desktop

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Looks at the repo's releases for this platform on GitHub once per launch and says whether the
 * newest is newer than the running build. Installs that can be replaced in place are then updated
 * by [DesktopUpdater]; for the rest the dialog opens the installer in the browser.
 *
 * Pre-releases and drafts are skipped, so a `-beta` desktop build is only ever nudged toward a
 * published release.
 */
internal object DesktopUpdateChecker {

    data class UpdateInfo(
        val version: String,
        val releaseUrl: String,
        /** The installer for this platform, or null when the release has none. */
        val downloadUrl: String?,
        val notes: String?,
        /** Every uploaded file in the release, by name — what [DesktopUpdater] picks from. */
        val assets: Map<String, String> = emptyMap(),
    )

    private const val RELEASES_URL = DesktopProject.RELEASES_API

    /**
     * The fork publishes each platform as its own release, told apart by the tag: win-v1.9.7.1 for
     * Windows, mac-v… for macOS. A build only ever looks at its own platform's releases, so a newer
     * macOS release is not offered to Windows. Null where this build has no releases of its own.
     */
    internal fun platformTagPrefix(): String? = when {
        DesktopPlatform.isWindows -> "win-v"
        DesktopPlatform.isMac -> "mac-v"
        else -> null
    }

    /**
     * The highest published release whose tag starts with [prefix], with its version. Drafts and
     * pre-releases are skipped, as GitHub's own "latest" skips them.
     */
    internal fun newestFor(releases: List<JsonObject>, prefix: String): Pair<JsonObject, String>? =
        releases
            .filter { it["draft"]?.jsonPrimitive?.booleanOrNull != true }
            .filter { it["prerelease"]?.jsonPrimitive?.booleanOrNull != true }
            .mapNotNull { release ->
                val tag = release["tag_name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                if (!tag.startsWith(prefix)) return@mapNotNull null
                release to tag.removePrefix(prefix)
            }
            .reduceOrNull { best, next -> if (isNewer(next.second, best.second)) next else best }

    val currentVersion: String = System.getProperty("laya.version") ?: "1.10.1.2-beta1"

    private val json = Json { ignoreUnknownKeys = true }

    private val http = HttpClient(CIO) {
        install(HttpTimeout) {
            requestTimeoutMillis = 15_000
            connectTimeoutMillis = 10_000
        }
    }

    suspend fun check(): UpdateInfo? = checkResult().getOrNull()

    /**
     * A newer release, null when this build is the newest, or a failure when GitHub could not be
     * asked or answered with something that is not a release list — which "Check for updates" has
     * to tell apart from being up to date.
     */
    suspend fun checkResult(): Result<UpdateInfo?> = runCatching {
        val response = http.get(RELEASES_URL) {
            header("Accept", "application/vnd.github+json")
        }
        if (!response.status.isSuccess()) error("GitHub answered HTTP ${response.status.value}")
        val releases = (json.parseToJsonElement(response.bodyAsText()) as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?: error("GitHub's answer was not a release list")
        val (release, latest) = newestFor(releases, platformTagPrefix() ?: return@runCatching null)
            ?: return@runCatching null
        val url = release["html_url"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
        if (!isNewer(latest, currentVersion)) return@runCatching null
        UpdateInfo(
            version = latest,
            releaseUrl = url,
            downloadUrl = installerUrl(release),
            notes = release["body"]?.jsonPrimitive?.contentOrNull,
            assets = release["assets"]?.jsonArray.orEmpty()
                .mapNotNull { it as? JsonObject }
                .filter { it["state"]?.jsonPrimitive?.contentOrNull == "uploaded" }
                .mapNotNull { asset ->
                    val name = asset["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val url = asset["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    name to url
                }
                .toMap(),
        )
    }

    /**
     * The release names its files `Laya-<version>-windows-x64-setup.exe` and
     * `Laya-<version>-linux-x86_64.AppImage` (see .github/workflows/release.yml); match on the
     * platform part so a version change does not matter.
     */
    private fun installerUrl(release: JsonObject): String? {
        val suffixes = when {
            DesktopPlatform.isWindows -> listOf("-windows-x64-setup.exe")
            DesktopPlatform.isLinux -> listOf(".AppImage", "-linux-amd64.deb")
            else -> return null
        }
        val assets = release["assets"]?.jsonArray?.mapNotNull { it as? JsonObject }.orEmpty()
        for (suffix in suffixes) {
            val hit = assets.firstOrNull { asset ->
                asset["name"]?.jsonPrimitive?.contentOrNull?.endsWith(suffix, ignoreCase = true) == true &&
                    asset["state"]?.jsonPrimitive?.contentOrNull == "uploaded"
            }
            hit?.get("browser_download_url")?.jsonPrimitive?.contentOrNull?.let { return it }
        }
        return null
    }

    private class Parsed(val parts: List<Int>, val preRelease: Boolean)

    private fun parse(raw: String): Parsed {
        val dash = raw.indexOf('-')
        val base = if (dash >= 0) raw.substring(0, dash) else raw
        return Parsed(base.split('.').map { it.toIntOrNull() ?: 0 }, dash >= 0)
    }

    /** Numeric comparison, with a `-betaN` build counted as older than the plain release it leads up to. */
    internal fun isNewer(latest: String, current: String): Boolean {
        val l = parse(latest)
        val c = parse(current)
        for (i in 0 until maxOf(l.parts.size, c.parts.size)) {
            val a = l.parts.getOrElse(i) { 0 }
            val b = c.parts.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return c.preRelease && !l.preRelease
    }
}
