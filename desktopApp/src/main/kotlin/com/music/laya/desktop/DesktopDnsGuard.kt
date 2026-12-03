package com.music.laya.desktop

import java.net.InetAddress
import java.net.UnknownHostException
import java.net.spi.InetAddressResolver
import java.net.spi.InetAddressResolver.LookupPolicy
import java.net.spi.InetAddressResolverProvider
import java.util.stream.Stream

/**
 * Process-wide DNS gate (JEP 418), registered in META-INF/services.
 *
 * With the app VPN on, a name lookup from this JVM would go to the Mac's own resolver — outside the
 * tunnel — and reveal what the app is talking to even though the connection itself is tunneled. So
 * while [DesktopNetwork.vpnActive], every lookup of a non-local name fails here. Proxied clients
 * never need one (they hand the name to the proxy); a client that ignored the proxy fails to resolve
 * instead of connecting directly. Direct mode passes everything to the system resolver.
 */
class DesktopDnsGuardProvider : InetAddressResolverProvider() {
    override fun get(configuration: Configuration): InetAddressResolver =
        DesktopDnsGuard(configuration.builtinResolver(), configuration.lookupLocalHostName())

    override fun name(): String = "laya-dns-guard"
}

class DesktopDnsGuard(
    private val system: InetAddressResolver,
    private val localHostName: String,
) : InetAddressResolver {
    override fun lookupByName(host: String, lookupPolicy: LookupPolicy): Stream<InetAddress> {
        if (DesktopNetwork.vpnActive && !allowedWhileTunneled(host)) {
            throw UnknownHostException("$host: DNS is not used outside the app VPN")
        }
        return system.lookupByName(host, lookupPolicy)
    }

    override fun lookupByAddress(addr: ByteArray): String {
        if (DesktopNetwork.vpnActive && !isLoopback(addr)) {
            throw UnknownHostException("reverse DNS is not used outside the app VPN")
        }
        return system.lookupByAddress(addr)
    }

    private fun allowedWhileTunneled(host: String): Boolean {
        val h = host.lowercase().trimEnd('.')
        return DesktopNetwork.isLocalHost(h) || h == localHostName.lowercase()
    }

    private fun isLoopback(addr: ByteArray) =
        (addr.size == 4 && addr[0] == 127.toByte()) ||
            (addr.size == 16 && addr.take(15).all { it == 0.toByte() } && addr[15] == 1.toByte())
}
