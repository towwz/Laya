package com.music.laya.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Every network client in the desktop app must take [DesktopNetwork]'s route, or the app VPN leaks.
 * The routing itself is tested end to end in [DesktopWireGuardTunnelTest]; this keeps new code from
 * quietly opening its own connections around it.
 */
class DesktopNetworkLeakLintTest {
    private val roots = listOf("src/main", "../desktopUi/src", "../shared/src/commonMain", "../shared/src/jvmSharedMain", "../shared/src/jvmMain")
        .map(::File).filter(File::isDirectory)

    private val sources: List<File> by lazy {
        roots.flatMap { root -> root.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList() }
    }

    /**
     * Android's own startup proxy (shared jvm code). Inert on desktop: it only acts once
     * Http.configureAtStartup is called, which [sharedHttpFollowsTheProcessRoute] rules out.
     */
    private val androidProxy = setOf("Http.kt", "AppProxyRoute.kt", "TlsProxySocketFactory.kt")

    private fun offenders(pattern: Regex, allowed: Set<String> = emptySet()): List<String> =
        sources.filter { it.name !in allowed }.flatMap { file ->
            file.readLines().mapIndexedNotNull { i, line ->
                val code = line.substringBefore("//").trim()
                if (code.startsWith("*") || code.startsWith("/*")) null
                else if (pattern.containsMatchIn(code)) "${file.path}:${i + 1}: ${line.trim()}" else null
            }
        }

    private fun assertNone(what: String, found: List<String>) =
        assertTrue(found.isEmpty(), "$what outside DesktopNetwork:\n" + found.joinToString("\n"))

    @Test
    fun sourcesAreScanned() = assertTrue(sources.size > 100, "scanned only ${sources.size} files")

    @Test
    fun javaHttpClientsAreBuiltThroughDesktopNetwork() =
        assertNone("java.net.http client", offenders(Regex("""HttpClient\.(newBuilder|newHttpClient)\("""), setOf("DesktopNetwork.kt")))

    @Test
    fun noKtorCioEngine() = assertNone("Ktor CIO engine", offenders(Regex("""engine\.cio|HttpClient\(CIO""")))

    @Test
    fun ktorCioIsNotOnTheClasspath() {
        // `HttpClient()` picks whichever engine is on the classpath; it must be OkHttp.
        assertFailsWith<ClassNotFoundException> { Class.forName("io.ktor.client.engine.cio.CIO") }
    }

    @Test
    fun nobodyElseDecidesTheProxy() = assertNone(
        "proxy override",
        offenders(Regex("""ProxySelector\.setDefault|Authenticator\.setDefault|Proxy\.NO_PROXY|\.proxy\(\s*null|java\.net\.useSystemProxies"""), setOf("DesktopNetwork.kt") + androidProxy),
    )

    /** The shared OkHttp has Android's own startup proxy; on desktop it must stay on the process route. */
    @Test
    fun sharedHttpFollowsTheProcessRoute() {
        assertTrue(com.music.laya.data.Http.configuredRoute.kind == com.music.laya.data.AppProxyKind.DIRECT)
        assertNone("Android startup proxy", offenders(Regex("""configureAtStartup\("""), setOf("Http.kt")))
    }

    @Test
    fun noUdpSockets() = assertNone("UDP socket", offenders(Regex("""DatagramSocket|MulticastSocket|DatagramChannel""")))

    @Test
    fun rawTcpOnlyOverUnixSockets() = assertNone(
        "raw socket",
        offenders(Regex("""SocketChannel\.open\((?!StandardProtocolFamily\.UNIX)|AsynchronousSocketChannel|\bjava\.net\.Socket\(|=\s*Socket\("""), setOf("DesktopNetwork.kt") + androidProxy),
    )

    @Test
    fun ffmpegNetworkOpensAreRouted() {
        val opening = sources.filter { f -> f.readText().contains(Regex("""avformat_open_input\(|avio_open2?\(""")) }
        val unrouted = opening.filter { !it.readText().contains("DesktopNetwork.applyToFfmpeg(") }
        assertTrue(opening.isNotEmpty(), "no FFmpeg opens found; the scan is broken")
        assertTrue(unrouted.isEmpty(), "FFmpeg opens without DesktopNetwork.applyToFfmpeg:\n" + unrouted.joinToString("\n"))
    }
}
