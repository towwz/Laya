package com.music.laya.desktop

import okhttp3.OkHttpClient
import okhttp3.Request
import org.bytedeco.ffmpeg.avformat.AVIOContext
import org.bytedeco.ffmpeg.avutil.AVDictionary
import org.bytedeco.ffmpeg.global.avformat.AVIO_FLAG_READ
import org.bytedeco.ffmpeg.global.avformat.avio_closep
import org.bytedeco.ffmpeg.global.avformat.avio_open2
import org.bytedeco.ffmpeg.global.avformat.avio_read
import org.bytedeco.ffmpeg.global.avformat.avformat_network_init
import org.bytedeco.ffmpeg.global.avutil.av_dict_free
import org.bytedeco.ffmpeg.global.avutil.av_dict_set
import org.bytedeco.javacpp.BytePointer
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * End to end, against a throw-away WireGuard peer (WireGuard/cmd/ytmuwg-testpeer) on loopback:
 * every client kind the desktop uses reaches `fixture.test` — a name that exists only in the
 * tunnel's DNS — and, with the engine stopped, every one of them fails rather than going direct.
 *
 * Needs Go and the engine library in the build (macOS); skipped elsewhere.
 */
class DesktopWireGuardTunnelTest {
    private val media = "ytmu-wireguard-range-fixture-0123456789"

    @Test
    fun appTrafficGoesThroughTheTunnelAndFailsClosed() {
        val go = System.getenv("PATH").orEmpty().split(File.pathSeparator).map { File(it, "go") }.firstOrNull { it.canExecute() }
            ?: File("/opt/homebrew/bin/go").takeIf { it.canExecute() }
        if (go == null || javaClass.getResource("/native/libytmuwg.dylib") == null) {
            println("SKIPPED: needs Go and libytmuwg.dylib (macOS build with Go)")
            return
        }
        val out = Files.createTempDirectory("laya-wg-test").toFile()
        val peer = ProcessBuilder(go.absolutePath, "run", "./cmd/ytmuwg-testpeer", "-out", out.absolutePath)
            .directory(File("../WireGuard")).redirectErrorStream(true)
            .redirectOutput(File(out, "peer.log")).start()
        try {
            val ready = File(out, "ready.json")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(180)
            while (!ready.isFile && System.nanoTime() < deadline && peer.isAlive) Thread.sleep(200)
            assertTrue(ready.isFile, "test peer did not start: " + File(out, "peer.log").readText())
            val conf = File(out, "client.conf").readBytes()
            val ssl = sslTrusting(File(out, "fixture.der").readBytes())

            DesktopNetwork.install(DesktopNetwork.Mode.VPN)
            DesktopNetwork.applyMode(DesktopNetwork.Mode.VPN)
            // Starting: blocked, never direct.
            assertTrue(DesktopNetwork.route !is DesktopNetwork.Route.Direct)

            DesktopWireGuard.restart { conf.copyOf() }
            awaitTrue("engine running") { DesktopWireGuard.state.value is DesktopWireGuard.State.Running }
            assertTrue(DesktopNetwork.route is DesktopNetwork.Route.Tunnel)

            // DNS outside the tunnel is refused.
            assertFailsWith<UnknownHostException> { InetAddress.getByName("example.com") }
            assertFailsWith<UnknownHostException> { InetAddress.getByName("fixture.test") }

            // OkHttp (shared data layer, Ktor's engine, Coil) through the default selector → SOCKS5.
            val okhttp = OkHttpClient.Builder()
                .sslSocketFactory(ssl.first.socketFactory, ssl.second)
                .callTimeout(20, TimeUnit.SECONDS).build()
            okhttp.newCall(Request.Builder().url("https://fixture.test/").build()).execute().use {
                assertEquals(200, it.code); assertEquals("through-tunnel", it.body.string())
            }
            okhttp.newCall(Request.Builder().url("http://media.fixture.test/").build()).execute().use {
                assertEquals(200, it.code)
            }

            // URLConnection (artwork, JavaFX WebView's loader) through the default selector.
            val conn = URI("https://fixture.test/").toURL().openConnection() as HttpsURLConnection
            conn.sslSocketFactory = ssl.first.socketFactory
            conn.connectTimeout = 20_000
            assertEquals("through-tunnel", conn.inputStream.use { String(it.readBytes()) })

            // java.net.http (streams, canvas, updater) through HTTP CONNECT with the proxy login.
            val java = DesktopNetwork.javaHttpClient().sslContext(ssl.first).connectTimeout(Duration.ofSeconds(20)).build()
            val ranged = java.send(
                HttpRequest.newBuilder(URI("https://media.fixture.test/media")).header("Range", "bytes=0-9").build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(206, ranged.statusCode()); assertEquals(media.take(10), ranged.body())

            // FFmpeg's own sockets, with the options the decoders set.
            assertEquals(media, ffmpegRead("https://fixture.test/media"))
            assertTrue(!DesktopNetwork.ffmpegMayOpen("http://fixture.test/media"))
            assertTrue(!DesktopNetwork.ffmpegMayOpen("tcp://1.1.1.1:80"))

            // Engine down: everything fails, nothing goes direct.
            DesktopWireGuard.stop()
            awaitTrue("route blocked") { DesktopNetwork.route is DesktopNetwork.Route.Blocked }
            assertFailsWith<IOException> {
                okhttp.newCall(Request.Builder().url("https://fixture.test/").build()).execute().close()
            }
            assertFailsWith<IOException> {
                java.send(HttpRequest.newBuilder(URI("https://fixture.test/")).build(), HttpResponse.BodyHandlers.discarding())
            }
            assertFailsWith<IOException> {
                (URI("https://fixture.test/").toURL().openConnection() as HttpsURLConnection).apply {
                    sslSocketFactory = ssl.first.socketFactory; connectTimeout = 5_000
                }.inputStream.close()
            }
            assertTrue(DesktopNetwork.ffmpegProxyUrl()!!.endsWith(":${DesktopNetwork.BLOCKED_PORT}"))
            assertFailsWith<IllegalStateException> { ffmpegRead("https://fixture.test/media") }
            assertFailsWith<UnknownHostException> { InetAddress.getByName("example.com") }
        } finally {
            DesktopWireGuard.stop()
            DesktopNetwork.applyMode(DesktopNetwork.Mode.DIRECT)
            peer.destroy()
            peer.waitFor(10, TimeUnit.SECONDS)
            out.deleteRecursively()
        }
    }

    private fun ffmpegRead(url: String): String {
        avformat_network_init()
        val options = AVDictionary(null)
        av_dict_set(options, "rw_timeout", "15000000", 0)
        DesktopNetwork.applyToFfmpeg(options, url, windowed = false)
        val io = AVIOContext(null)
        try {
            check(avio_open2(io, url, AVIO_FLAG_READ, null, options) >= 0) { "FFmpeg could not open $url" }
            val buffer = BytePointer(4096L)
            val n = avio_read(io, buffer, 4096)
            check(n > 0) { "FFmpeg read nothing" }
            return buffer.getString().take(n)
        } finally {
            avio_closep(io)
            av_dict_free(options)
        }
    }

    private fun sslTrusting(der: ByteArray): Pair<SSLContext, X509TrustManager> {
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null); setCertificateEntry("fixture", cert) }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        val tm = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        return SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) } to tm
    }

    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!condition()) {
            if (System.nanoTime() > deadline) fail("timed out waiting for $what (state=${DesktopWireGuard.state.value})")
            Thread.sleep(100)
        }
    }
}
