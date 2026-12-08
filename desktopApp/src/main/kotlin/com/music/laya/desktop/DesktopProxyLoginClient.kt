package com.music.laya.desktop

import java.net.Authenticator
import java.net.CookieHandler
import java.net.ProxySelector
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters

/**
 * A java.net.http client that logs in to the app VPN's proxy with a `Proxy-Authorization` header on
 * each request instead of an [Authenticator].
 *
 * A client with an authenticator drops every `Authorization` header its callers set: the JDK leaves
 * that header to the authenticator. Apple Music's catalogue and Spotify both want a bearer token in
 * it, so with the authenticator the motion-artwork lookups went out bare and came back 401. Without
 * one, the JDK sends a caller's `Proxy-Authorization` on the CONNECT to the proxy only, never to the
 * site, and leaves `Authorization` alone.
 */
internal class DesktopProxyLoginClient private constructor(
    private val delegate: HttpClient,
    private val login: (java.net.URI) -> String?,
) : HttpClient() {

    private fun withLogin(request: HttpRequest): HttpRequest {
        val header = login(request.uri()) ?: return request
        return HttpRequest.newBuilder(request) { name, _ -> !name.equals(PROXY_AUTHORIZATION, ignoreCase = true) }
            .header(PROXY_AUTHORIZATION, header)
            .build()
    }

    override fun <T> send(request: HttpRequest, handler: HttpResponse.BodyHandler<T>): HttpResponse<T> =
        delegate.send(withLogin(request), handler)

    override fun <T> sendAsync(
        request: HttpRequest,
        handler: HttpResponse.BodyHandler<T>,
    ): CompletableFuture<HttpResponse<T>> = delegate.sendAsync(withLogin(request), handler)

    override fun <T> sendAsync(
        request: HttpRequest,
        handler: HttpResponse.BodyHandler<T>,
        pushPromiseHandler: HttpResponse.PushPromiseHandler<T>?,
    ): CompletableFuture<HttpResponse<T>> = delegate.sendAsync(withLogin(request), handler, pushPromiseHandler)

    override fun cookieHandler(): Optional<CookieHandler> = delegate.cookieHandler()
    override fun connectTimeout(): Optional<Duration> = delegate.connectTimeout()
    override fun followRedirects(): Redirect = delegate.followRedirects()
    override fun proxy(): Optional<ProxySelector> = delegate.proxy()
    override fun sslContext(): SSLContext = delegate.sslContext()
    override fun sslParameters(): SSLParameters = delegate.sslParameters()
    override fun authenticator(): Optional<Authenticator> = delegate.authenticator()
    override fun version(): Version = delegate.version()
    override fun executor(): Optional<Executor> = delegate.executor()
    override fun shutdown() = delegate.shutdown()
    override fun shutdownNow() = delegate.shutdownNow()
    override fun awaitTermination(duration: Duration): Boolean = delegate.awaitTermination(duration)
    override fun isTerminated(): Boolean = delegate.isTerminated
    override fun close() = delegate.close()

    /** Configures the underlying client; [build] wraps it. Any authenticator set here is ignored. */
    class Builder(
        private val delegate: HttpClient.Builder,
        private val login: (java.net.URI) -> String?,
    ) : HttpClient.Builder {
        override fun cookieHandler(handler: CookieHandler) = apply { delegate.cookieHandler(handler) }
        override fun connectTimeout(duration: Duration) = apply { delegate.connectTimeout(duration) }
        override fun sslContext(context: SSLContext) = apply { delegate.sslContext(context) }
        override fun sslParameters(parameters: SSLParameters) = apply { delegate.sslParameters(parameters) }
        override fun executor(executor: Executor) = apply { delegate.executor(executor) }
        override fun followRedirects(policy: Redirect) = apply { delegate.followRedirects(policy) }
        override fun version(version: Version) = apply { delegate.version(version) }
        override fun priority(priority: Int) = apply { delegate.priority(priority) }
        override fun proxy(selector: ProxySelector) = apply { delegate.proxy(selector) }

        // An authenticator would bring back the very header-dropping this class exists to avoid.
        override fun authenticator(authenticator: Authenticator) = this

        override fun localAddress(localAddr: java.net.InetAddress) = apply { delegate.localAddress(localAddr) }
        override fun build(): HttpClient = DesktopProxyLoginClient(delegate.build(), login)
    }

    private companion object {
        const val PROXY_AUTHORIZATION = "Proxy-Authorization"
    }
}
