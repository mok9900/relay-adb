package kr.dot.relay

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.NetworkInterface
import java.util.Collections

internal class LocalNetworks(context: Context) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    @Suppress("DEPRECATION")
    fun snapshot(): List<InterfaceAddress> {
        val live = runCatching { Collections.list(NetworkInterface.getNetworkInterfaces()) }
            .getOrDefault(emptyList()).filter { runCatching { it.isUp }.getOrDefault(false) }
        val byLinks = runCatching {
            val mgr = cm ?: return@runCatching emptyList()
            mgr.allNetworks.flatMap { n ->
                val caps = mgr.getNetworkCapabilities(n) ?: return@flatMap emptyList()
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@flatMap emptyList()
                val links = mgr.getLinkProperties(n) ?: return@flatMap emptyList()
                val name = links.interfaceName ?: return@flatMap emptyList()
                val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                links.linkAddresses.mapNotNull { l -> l.address.hostAddress?.let { InterfaceAddress(it, name, wifi) } }
            }
        }.getOrDefault(emptyList())
        val wifiIfaces = byLinks.filter { it.wifi }.map { it.iface }.toSet()
        val byIfaces = live.flatMap { n ->
            Collections.list(n.inetAddresses).filterNot { it.isAnyLocalAddress || it.isMulticastAddress }
                .mapNotNull { it.hostAddress?.let { host -> InterfaceAddress(host, n.name, n.name in wifiIfaces) } }
        }
        return (byLinks + byIfaces).distinctBy { it.host.substringBefore('%') to it.iface }
            .sortedWith(compareByDescending<InterfaceAddress> { it.wifi }.thenBy { it.iface }.thenBy { it.host })
    }
    fun check(host: String, port: String, allowManualLan: Boolean = true) =
        Endpoint.parse(host, port, snapshot(), allowManualLan)
}
