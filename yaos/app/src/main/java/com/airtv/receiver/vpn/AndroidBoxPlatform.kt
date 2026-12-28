package com.airtv.receiver.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.system.OsConstants
import io.nekohasekai.libbox.*
import java.net.NetworkInterface as JavaNetworkInterface

internal open class AndroidBoxPlatform(context: Context) : PlatformInterface, CommandServerHandler {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    @Volatile private var networkListener: ConnectivityManager.NetworkCallback? = null

    override fun openTun(options: TunOptions): Int = error("TUN unavailable")
    override fun autoDetectInterfaceControl(fd: Int) = Unit
    override fun usePlatformAutoDetectInterfaceControl() = true
    override fun includeAllNetworks() = false
    override fun underNetworkExtension() = false
    override fun usePlatformBridge() = false
    override fun usePlatformShell() = false
    override fun useProcFS() = false
    override fun localDNSTransport(): LocalDNSTransport? = null
    override fun clearDNSCache() = Unit
    override fun checkPlatformShell() = Unit
    override fun createBridge(options: BridgeOptions): BridgeSession = error("Bridge unavailable")
    override fun lookupSFTPServer() = ""
    override fun lookupUser(username: String): PlatformUser = error("User lookup unavailable")
    override fun openShellSession(user: PlatformUser, command: String, environ: StringIterator, term: String, rows: Int, cols: Int): ShellSession = error("Shell unavailable")
    override fun readSystemSSHHostKey() = ""
    override fun readWIFIState(): WIFIState? = null
    override fun registerMyInterface(name: String) = Unit
    override fun tailscaleHostname() = ""
    override fun startNeighborMonitor(listener: NeighborUpdateListener) = Unit
    override fun closeNeighborMonitor(listener: NeighborUpdateListener) = Unit
    override fun sendNotification(notification: io.nekohasekai.libbox.Notification) = Unit
    override fun cancelNotification(identifier: String, typeID: Int) = Unit
    override fun findConnectionOwner(ipProtocol: Int, sourceAddress: String, sourcePort: Int, destinationAddress: String, destinationPort: Int): ConnectionOwner = error("Process lookup unavailable")

    override fun getInterfaces(): NetworkInterfaceIterator {
        val links = connectivity.allNetworks.mapNotNull(connectivity::getLinkProperties)
            .associateBy { it.interfaceName }
        val interfaces = JavaNetworkInterface.getNetworkInterfaces()?.toList().orEmpty().map { item ->
            io.nekohasekai.libbox.NetworkInterface().apply {
                name = item.name
                index = item.index
                mtu = item.mtu
                if (links.containsKey(item.name) && item.isUp) {
                    flags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
                }
                dnsServer = StringList(links[item.name]?.dnsServers.orEmpty().mapNotNull { it.hostAddress })
                addresses = StringList(item.interfaceAddresses.mapNotNull { address ->
                    val host = address.address.hostAddress?.substringBefore('%') ?: return@mapNotNull null
                    "$host/${address.networkPrefixLength}"
                })
            }
        }.iterator()
        return object : NetworkInterfaceIterator {
            override fun hasNext() = interfaces.hasNext()
            override fun next() = interfaces.next()
        }
    }

    protected open fun onNetworkChange(action: NetworkHandover.Action) = Unit

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        val main = Handler(Looper.getMainLooper())
        val handover = NetworkHandover()
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var current: Network? = null
            private var metered = false
            private var properties: LinkProperties? = null

            private fun publish(network: Network, link: LinkProperties) {
                val name = link.interfaceName ?: return
                val index = runCatching { JavaNetworkInterface.getByName(name)?.index }.getOrNull() ?: return
                val addresses = link.linkAddresses.mapNotNull { it.address.hostAddress }.toSet()
                if (index <= 0 || addresses.isEmpty()) return
                val action = handover.ready(network.networkHandle, name, index, addresses)
                // Forward DNS and metering changes even when playback can stay on the same route.
                listener.updateDefaultInterface(name, index, metered, false)
                if (action != NetworkHandover.Action.IGNORE) onNetworkChange(action)
            }

            fun select(network: Network) {
                if (network != current) {
                    current = network
                    properties = null
                    metered = false
                }
                handover.available(network.networkHandle)
            }

            override fun onAvailable(network: Network) {
                main.post {
                    if (networkListener !== this) return@post
                    select(network)
                    // Before Android 8 an initial link-properties callback is not guaranteed.
                    if (Build.VERSION.SDK_INT < 26) {
                        properties = connectivity.getLinkProperties(network)
                        properties?.let { publish(network, it) }
                    }
                }
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                main.post {
                    if (networkListener !== this || current != network) return@post
                    val action = handover.validation(network.networkHandle,
                        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                    if (action != NetworkHandover.Action.IGNORE) onNetworkChange(action)
                    val next = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    if (metered != next) {
                        metered = next
                        properties?.let { publish(network, it) }
                    }
                }
            }

            override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) {
                main.post {
                    if (networkListener !== this || current != network) return@post
                    properties = link
                    publish(network, link)
                }
            }

            override fun onLost(network: Network) {
                main.post {
                    if (networkListener !== this || handover.lost(network.networkHandle) != NetworkHandover.Action.OFFLINE) return@post
                    current = null
                    properties = null
                    listener.updateDefaultInterface("", -1, false, false)
                    onNetworkChange(NetworkHandover.Action.OFFLINE)
                }
            }

            fun initialize(network: Network?) {
                if (network != null) {
                    select(network)
                    val capabilities = connectivity.getNetworkCapabilities(network)
                    metered = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
                    handover.validation(network.networkHandle,
                        capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
                    val link = connectivity.getLinkProperties(network)
                    if (link != null) {
                        properties = link
                        publish(network, link)
                        return
                    }
                }
                listener.updateDefaultInterface("", -1, false, false)
            }
        }
        callback.initialize(connectivity.activeNetwork?.takeIf {
            val capabilities = connectivity.getNetworkCapabilities(it)
            capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        })
        networkListener = callback
        if (Build.VERSION.SDK_INT >= 31) {
            connectivity.registerBestMatchingNetworkCallback(request, callback, main)
        } else {
            connectivity.requestNetwork(request, callback)
        }
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        closeMonitor()
    }

    fun closeMonitor() {
        val callback = networkListener ?: return
        networkListener = null
        connectivity.unregisterNetworkCallback(callback)
    }

    override fun serviceReload() = Unit
    override fun serviceStop() = Unit
    override fun getSystemProxyStatus() = SystemProxyStatus().apply { available = false; enabled = false }
    override fun setSystemProxyEnabled(enabled: Boolean) = Unit
    override fun triggerNativeCrash() = Unit
    override fun writeDebugMessage(message: String) = Unit
    override fun connectSSHAgent() = -1

}

internal object BoxRuntime {
    private var initialized = false

    @Synchronized
    fun initialize(context: Context) {
        if (initialized) return
        Libbox.setup(SetupOptions().apply {
            basePath = context.filesDir.path
            workingPath = context.filesDir.path
            tempPath = context.cacheDir.path
            logMaxLines = 100
        })
        initialized = true
    }
}

internal class StringList(values: List<String>) : StringIterator {
    private val iterator = values.iterator()
    private val size = values.size
    override fun hasNext() = iterator.hasNext()
    override fun next() = iterator.next()
    override fun len() = size
}
