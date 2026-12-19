package com.music.laya.desktop

import com.music.laya.connect.CONNECT_SERVICE_TYPE
import com.music.laya.connect.ConnectDiscovery
import com.music.laya.connect.ConnectIdentity
import com.music.laya.connect.ConnectLan
import com.music.laya.connect.ConnectPlatform
import com.music.laya.connect.ConnectService
import com.music.laya.connect.ConnectTxt
import com.music.laya.connect.PROTOCOL_VERSION
import java.net.Inet4Address
import java.net.InetAddress
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener

/**
 * Laya Connect's mDNS on the desktop, by JmDNS (Apache-2.0). Bound to the first LAN IPv4 address:
 * JmDNS on every interface at once (JmmDNS) is unreliable, and the phone is on the Wi-Fi network
 * anyway.
 */
internal class DesktopConnectDiscovery : ConnectDiscovery {

    @Volatile private var jmdns: JmDNS? = null
    @Volatile private var listener: ServiceListener? = null

    override fun start(
        self: ConnectIdentity,
        port: Int,
        onFound: (ConnectService) -> Unit,
        onLost: (instanceName: String) -> Unit,
    ) {
        stop()
        val address = ConnectLan.firstLanIpv4() ?: InetAddress.getLocalHost()
        val dns = JmDNS.create(address, "laya-${self.id.take(8)}")
        jmdns = dns
        val info = ServiceInfo.create(
            CONNECT_SERVICE_TYPE + "local.",
            self.name,
            port,
            0,
            0,
            mapOf(
                ConnectTxt.ID to self.id,
                ConnectTxt.VERSION to PROTOCOL_VERSION.toString(),
                ConnectTxt.PLATFORM to self.platform.wire,
            ),
        )
        dns.registerService(info)
        val serviceListener = object : ServiceListener {
            override fun serviceAdded(event: ServiceEvent) {
                // Ask for the address and TXT; serviceResolved follows.
                event.dns.requestServiceInfo(event.type, event.name, 3_000)
            }

            override fun serviceRemoved(event: ServiceEvent) = onLost(event.name)

            override fun serviceResolved(event: ServiceEvent) {
                event.info.toConnectService()?.let(onFound)
            }
        }
        listener = serviceListener
        dns.addServiceListener(CONNECT_SERVICE_TYPE + "local.", serviceListener)
    }

    override fun stop() {
        val dns = jmdns ?: return
        jmdns = null
        listener?.let { dns.removeServiceListener(CONNECT_SERVICE_TYPE + "local.", it) }
        listener = null
        runCatching { dns.unregisterAllServices() }
        runCatching { dns.close() }
    }

    private fun ServiceInfo.toConnectService(): ConnectService? {
        val id = getPropertyString(ConnectTxt.ID)?.takeIf { it.isNotBlank() } ?: return null
        val version = getPropertyString(ConnectTxt.VERSION)?.toIntOrNull() ?: return null
        val host = inet4Addresses.firstOrNull { ConnectLan.isLanAddress(it) }
            ?: inetAddresses.firstOrNull { it is Inet4Address || ConnectLan.isLanAddress(it) }
            ?: return null
        return ConnectService(
            id = id,
            instanceName = name,
            name = name,
            platform = ConnectPlatform.fromWire(getPropertyString(ConnectTxt.PLATFORM)),
            version = version,
            host = host.hostAddress,
            port = port,
        )
    }
}
