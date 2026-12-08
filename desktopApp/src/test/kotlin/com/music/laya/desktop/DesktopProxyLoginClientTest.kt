package com.music.laya.desktop

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopProxyLoginClientTest {

    @AfterTest
    fun direct() = DesktopNetwork.applyMode(DesktopNetwork.Mode.DIRECT)

    /** Apple Music's and Spotify's bearer tokens went out stripped, and motion artwork came back 401. */
    @Test
    fun aCallersAuthorizationHeaderGoesOut() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = exchange.requestHeaders.getFirst("Authorization").orEmpty().toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val client = DesktopNetwork.javaHttpClient().build()
            val response = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.address.port}/"))
                    .header("Authorization", "Bearer abc").GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals("Bearer abc", response.body())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun theTunnelLoginGoesToTheProxyOnly() {
        val proxy = ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())
        val seen = CompletableFuture<List<String>>()
        thread(isDaemon = true) {
            proxy.accept().use { socket ->
                val reader = socket.getInputStream().bufferedReader()
                seen.complete(generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList())
                socket.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n".toByteArray())
            }
        }
        DesktopNetwork.applyMode(DesktopNetwork.Mode.VPN)
        DesktopNetwork.tunnelUp(proxy.localPort, PasswordAuthentication("user", "pass".toCharArray()))
        runCatching {
            DesktopNetwork.javaHttpClient().build().send(
                HttpRequest.newBuilder(URI.create("https://example.com/x"))
                    .header("Authorization", "Bearer secret").GET().build(),
                HttpResponse.BodyHandlers.discarding(),
            )
        }
        val head = seen.get(10, TimeUnit.SECONDS)
        proxy.close()
        assertTrue(head.first().startsWith("CONNECT example.com:443"))
        assertTrue(head.any { it == "Proxy-Authorization: Basic dXNlcjpwYXNz" }, head.toString())
        assertFalse(head.any { it.startsWith("Authorization", ignoreCase = true) }, head.toString())
    }
}
