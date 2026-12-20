package com.music.laya.desktop

/** What this build is made of, and on what terms. */
internal data class DesktopLicense(
    val name: String,
    val license: String,
    val url: String,
    val note: String = "",
)

/** Grouped the way someone checking a licence actually reads. */
internal data class DesktopLicenseGroup(
    val title: String,
    val entries: List<DesktopLicense>,
)

internal object DesktopLicenses {

    val groups: List<DesktopLicenseGroup> = listOf(
        DesktopLicenseGroup(
            "This application",
            listOf(
                DesktopLicense(
                    "Laya",
                    "GPL-3.0-or-later",
                    "https://www.gnu.org/licenses/gpl-3.0.html",
                    "Your music, your way.",
                ),
            ),
        ),
        DesktopLicenseGroup(
            "macOS port (towwz/Laya)",
            listOf(
                DesktopLicense(
                    "Laya macOS port",
                    "GPL-3.0-or-later",
                    "https://github.com/towwz/Laya",
                    "Built on impin2rex/Laya, with the 04pril/Laya iOS fork's features (both GPL-3.0): " +
                        "app-only WireGuard, YouTube mode, macOS media keys and more. Source in the repository.",
                ),
                DesktopLicense(
                    "wireguard-go",
                    "MIT",
                    "https://git.zx2c4.com/wireguard-go",
                    "The app VPN's WireGuard implementation (WireGuard/, from the 04pril/Laya fork). " +
                        "WireGuard is a registered trademark of Jason A. Donenfeld.",
                ),
                DesktopLicense(
                    "gVisor netstack",
                    "Apache-2.0",
                    "https://gvisor.dev",
                    "The userspace TCP/IP stack the tunnel runs on.",
                ),
                DesktopLicense(
                    "Go x/crypto, x/net, x/sys, x/time",
                    "BSD-3-Clause",
                    "https://go.googlesource.com",
                    "Full texts: WireGuard/THIRD_PARTY_LICENSES.txt in the source.",
                ),
                DesktopLicense("google/btree", "Apache-2.0", "https://github.com/google/btree"),
            ),
        ),
        DesktopLicenseGroup(
            "Audio",
            listOf(
                DesktopLicense(
                    "FFmpeg",
                    "LGPL-2.1-or-later",
                    "https://ffmpeg.org",
                    "Decoding, demuxing and resampling. The LGPL build is used " +
                        "deliberately; the GPL-enabled variant is not shipped.",
                ),
                DesktopLicense(
                    "JavaCPP / JavaCPP Presets",
                    "Apache-2.0",
                    "https://github.com/bytedeco/javacpp",
                    "The bridge from the JVM to FFmpeg.",
                ),
                DesktopLicense(
                    "OpenJFX",
                    "GPL-2.0-with-classpath-exception",
                    "https://openjfx.io",
                    "Video playback for animated cover art. Audio no longer goes through it.",
                ),
            ),
        ),
        DesktopLicenseGroup(
            "Application framework",
            listOf(
                DesktopLicense("Kotlin and kotlinx", "Apache-2.0", "https://kotlinlang.org"),
                DesktopLicense(
                    "Compose Multiplatform",
                    "Apache-2.0",
                    "https://www.jetbrains.com/lp/compose-multiplatform/",
                    "The user interface, shared with the Android application.",
                ),
                DesktopLicense("Ktor", "Apache-2.0", "https://ktor.io"),
                DesktopLicense(
                    "JmDNS",
                    "Apache-2.0",
                    "https://github.com/jmdns/jmdns",
                    "Finds Laya on your phone for Laya Connect.",
                ),
                DesktopLicense(
                    "Haze",
                    "Apache-2.0",
                    "https://github.com/chrisbanes/haze",
                    "The backdrop blur behind the floating bars, as on Android.",
                ),
                DesktopLicense("SLF4J", "MIT", "https://www.slf4j.org"),
            ),
        ),
        DesktopLicenseGroup(
            "Sources and integration",
            listOf(
                DesktopLicense(
                    "NewPipeExtractor",
                    "GPL-3.0-or-later",
                    "https://github.com/TeamNewPipe/NewPipeExtractor",
                    "Stream URL deobfuscation, the same component the Android build uses.",
                ),
                DesktopLicense(
                    "GraalVM JavaScript",
                    "UPL-1.0",
                    "https://www.graalvm.org",
                    "Runs source modules in a sandbox with no access to host classes.",
                ),
                DesktopLicense(
                    "dbus-java",
                    "MIT",
                    "https://github.com/hypfvieh/dbus-java",
                    "MPRIS media controls and the system tray icon and menu.",
                ),
                DesktopLicense(
                    "junixsocket",
                    "Apache-2.0",
                    "https://github.com/kohlschutter/junixsocket",
                    "Unix domain sockets for the session bus.",
                ),
            ),
        ),
    )
}
