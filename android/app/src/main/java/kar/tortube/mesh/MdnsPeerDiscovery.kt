package kar.tortube.mesh

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * RFC 6762 mDNS / DNS-SD (`_tortube._tcp.`) local peer discovery.
 *
 * Unlike BitTorrent LSD multicast (239.192.152.143:6771), mDNS works reliably on
 * Android Wi-Fi hotspots, mesh routers, and APs that filter non-standard multicast groups,
 * discovering nearby TorTube peers in <100 ms with both their TCP and UDP ports.
 */
class MdnsPeerDiscovery(
    context: Context,
    private val selfPeerId: String,
    private val onPeerDiscovered: (udpEndpoint: InetSocketAddress, tcpPort: Int) -> Unit,
) {
    private val nsdManager: NsdManager? =
        runCatching { context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager }.getOrNull()
    private val running = AtomicBoolean(false)
    private val resolving = ConcurrentHashMap.newKeySet<String>()
    private val activeCallbacks = ConcurrentHashMap<String, Any>()
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    fun start(udpPort: Int, tcpPort: Int) {
        val mgr = nsdManager ?: return
        if (udpPort !in 1..65535 || tcpPort !in 1..65535) return
        if (!running.compareAndSet(false, true)) return

        // Encode peerId + UDP port in the service instance name so resolvers get both UDP & TCP ports in 1 step.
        val serviceName = "tt-${selfPeerId.take(10)}-$udpPort"
        val info = NsdServiceInfo().apply {
            this.serviceName = serviceName
            this.serviceType = SERVICE_TYPE
            this.port = tcpPort
        }

        val regListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                Log.d(TAG, "mDNS registered: ${serviceInfo.serviceName} tcp=$tcpPort udp=$udpPort")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS registration failed: $errorCode")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        registrationListener = regListener
        runCatching { mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, regListener) }

        val discListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName ?: return
                if (!name.startsWith("tt-")) return
                if (name.startsWith("tt-${selfPeerId.take(10)}-")) return
                if (!resolving.add(name)) return
                resolveService(mgr, serviceInfo, name)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName ?: return
                resolving.remove(name)
                unregisterCallback(mgr, name)
            }

            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                runCatching { mgr.stopServiceDiscovery(this) }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        discoveryListener = discListener
        runCatching { mgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discListener) }
    }

    private fun unregisterCallback(mgr: NsdManager, name: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val cb = activeCallbacks.remove(name) as? NsdManager.ServiceInfoCallback ?: return
            runCatching { mgr.unregisterServiceInfoCallback(cb) }
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveService(mgr: NsdManager, serviceInfo: NsdServiceInfo, name: String) {
        val udpPort = name.substringAfterLast('-', "").toIntOrNull() ?: 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                val cb = object : NsdManager.ServiceInfoCallback {
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                        activeCallbacks.remove(name, this)
                        resolving.remove(name)
                    }

                    override fun onServiceUpdated(resolved: NsdServiceInfo) {
                        val host = resolved.hostAddresses.firstOrNull { !it.isLoopbackAddress && !it.isAnyLocalAddress }
                        val tcp = resolved.port
                        if (host != null && tcp in 1..65535) {
                            val targetUdp = if (udpPort in 1..65535) udpPort else tcp
                            onPeerDiscovered(InetSocketAddress(host, targetUdp), tcp)
                        }
                        activeCallbacks.remove(name, this)
                        runCatching { mgr.unregisterServiceInfoCallback(this) }
                        resolving.remove(name)
                    }

                    override fun onServiceLost() {
                        activeCallbacks.remove(name, this)
                        runCatching { mgr.unregisterServiceInfoCallback(this) }
                        resolving.remove(name)
                    }

                    override fun onServiceInfoCallbackUnregistered() {
                        activeCallbacks.remove(name, this)
                    }
                }
                activeCallbacks[name] = cb
                mgr.registerServiceInfoCallback(serviceInfo, { it.run() }, cb)
            }.onFailure {
                activeCallbacks.remove(name)
                resolving.remove(name)
            }
        } else {
            runCatching {
                mgr.resolveService(
                    serviceInfo,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                            resolving.remove(name)
                        }

                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            val host = resolved.host
                            val tcp = resolved.port
                            if (host != null && !host.isLoopbackAddress && !host.isAnyLocalAddress && tcp in 1..65535) {
                                val targetUdp = if (udpPort in 1..65535) udpPort else tcp
                                onPeerDiscovered(InetSocketAddress(host, targetUdp), tcp)
                            }
                            resolving.remove(name)
                        }
                    },
                )
            }.onFailure { resolving.remove(name) }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        val mgr = nsdManager ?: return
        registrationListener?.let { runCatching { mgr.unregisterService(it) } }
        discoveryListener?.let { runCatching { mgr.stopServiceDiscovery(it) } }
        registrationListener = null
        discoveryListener = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            activeCallbacks.values.forEach { cb ->
                (cb as? NsdManager.ServiceInfoCallback)?.let { runCatching { mgr.unregisterServiceInfoCallback(it) } }
            }
        }
        activeCallbacks.clear()
        resolving.clear()
    }

    companion object {
        private const val TAG = "MdnsPeerDiscovery"
        private const val SERVICE_TYPE = "_tortube._tcp."
    }
}
