package com.music.laya.connect

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.InetAddress

/**
 * Laya Connect's mDNS on Android: the platform's [NsdManager]. Services found are resolved one at
 * a time, because releases before 14 refuse a second resolve while one is running.
 */
internal class AndroidConnectDiscovery(context: Context) : ConnectDiscovery {

    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val main = Handler(Looper.getMainLooper())
    private val type = CONNECT_SERVICE_TYPE.trimEnd('.')

    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private val pending = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    @Volatile private var active = false

    private var onFound: (ConnectService) -> Unit = {}
    private var onLost: (String) -> Unit = {}

    override fun start(
        self: ConnectIdentity,
        port: Int,
        onFound: (ConnectService) -> Unit,
        onLost: (instanceName: String) -> Unit,
    ) {
        stop()
        this.onFound = onFound
        this.onLost = onLost
        active = true
        val info = NsdServiceInfo().apply {
            serviceName = self.name
            serviceType = type
            setPort(port)
            setAttribute(ConnectTxt.ID, self.id)
            setAttribute(ConnectTxt.VERSION, PROTOCOL_VERSION.toString())
            setAttribute(ConnectTxt.PLATFORM, self.platform.wire)
        }
        val registered = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        registration = registered
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registered)

        val browsing = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceFound(info: NsdServiceInfo) {
                main.post {
                    pending.addLast(info)
                    resolveNext()
                }
            }
            override fun onServiceLost(info: NsdServiceInfo) {
                main.post { this@AndroidConnectDiscovery.onLost(info.serviceName) }
            }
        }
        discovery = browsing
        nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, browsing)
    }

    @Suppress("DEPRECATION") // resolveService is the call every supported release has.
    private fun resolveNext() {
        if (!active || resolving) return
        val next = pending.removeFirstOrNull() ?: return
        resolving = true
        nsd.resolveService(
            next,
            object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    main.post {
                        resolving = false
                        resolveNext()
                    }
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    main.post {
                        resolving = false
                        if (active) info.toConnectService()?.let(onFound)
                        resolveNext()
                    }
                }
            },
        )
    }

    override fun stop() {
        active = false
        main.post {
            pending.clear()
            resolving = false
        }
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discovery = null
    }

    private fun NsdServiceInfo.toConnectService(): ConnectService? {
        val attributes = attributes ?: return null
        fun text(key: String) = attributes[key]?.decodeToString()
        val id = text(ConnectTxt.ID)?.takeIf { it.isNotBlank() } ?: return null
        val version = text(ConnectTxt.VERSION)?.toIntOrNull() ?: return null
        val address = hostAddress() ?: return null
        return ConnectService(
            id = id,
            instanceName = serviceName,
            name = serviceName,
            platform = ConnectPlatform.fromWire(text(ConnectTxt.PLATFORM)),
            version = version,
            host = address,
            port = port,
        )
    }

    @Suppress("DEPRECATION")
    private fun NsdServiceInfo.hostAddress(): String? {
        val addresses: List<InetAddress> = if (Build.VERSION.SDK_INT >= 34) hostAddresses else listOfNotNull(host)
        return (addresses.firstOrNull { it is java.net.Inet4Address && ConnectLan.isLanAddress(it) }
            ?: addresses.firstOrNull { ConnectLan.isLanAddress(it) })?.hostAddress
    }
}
