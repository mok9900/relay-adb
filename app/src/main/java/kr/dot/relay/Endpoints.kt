package kr.dot.relay

import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

data class InterfaceAddress(val host: String, val iface: String, val wifi: Boolean)
enum class AddressScope { LOOPBACK, THIS_DEVICE, MANUAL_LAN }
data class Endpoint(
    val host: String, val port: Int, val scope: AddressScope, val iface: String? = null
) {
    override fun toString() = if (':' in host) "[$host]:$port" else "$host:$port"
    fun socketAddress(): InetAddress {
        val bare = host.substringBefore('%')
        val addr = NumericAddress.parse(bare)
        val zone = host.substringAfter('%', "")
        if (zone.isEmpty()) return addr
        val networkInterface = NetworkInterface.getByName(zone)
            ?: throw IllegalArgumentException("Network interface is no longer available.")
        return Inet6Address.getByAddress(null, addr.address, networkInterface)
    }

    companion object {
        fun parse(host: String, rawPort: String, owned: List<InterfaceAddress> = emptyList(), allowManualLan: Boolean = true): Endpoint {
            val port = rawPort.trim().toIntOrNull()?.takeIf { it in 1..65535 }
                ?: throw IllegalArgumentException("포트는 1~65535 / Port must be 1–65535.")
            val text = host.trim().let {
                if (it.startsWith('[') && it.endsWith(']')) it.substring(1, it.length - 1) else it
            }
            val bare = text.substringBefore('%')
            val zone = text.substringAfter('%', "")
            require('%' !in text || (':' in bare && zone.matches(Regex("[A-Za-z0-9_.-]{1,32}")))) {
                "IPv6 인터페이스 접미사가 올바르지 않습니다."
            }
            val addr = NumericAddress.parse(bare)
            require(!addr.isAnyLocalAddress && !addr.isMulticastAddress &&
                !(addr.address.size == 4 && addr.address[0].toInt() and 255 >= 240)) { "사용할 수 없는 IP 주소입니다." }
            if (addr.isLoopbackAddress) {
                require(zone.isEmpty()) { "루프백에 인터페이스 접미사를 지정하지 마세요." }
                return Endpoint(addr.hostAddress.orEmpty(), port, AddressScope.LOOPBACK)
            }
            val matches = owned.filter { current ->
                runCatching { NumericAddress.parse(current.host.substringBefore('%')).address.contentEquals(addr.address) }
                    .getOrDefault(false) && (zone.isEmpty() || zone == current.iface)
            }.distinctBy { it.iface }
            if (addr is Inet6Address && addr.isLinkLocalAddress) {
                val owner = matches.singleOrNull()
                    ?: throw IllegalArgumentException("IPv6 링크 로컬 주소에 현재 기기 인터페이스(%이름)를 지정하세요.")
                return Endpoint(addr.hostAddress.orEmpty() + "%" + owner.iface, port, AddressScope.THIS_DEVICE, owner.iface)
            }
            require(zone.isEmpty()) { "인터페이스 접미사는 링크 로컬 IPv6에만 사용할 수 있습니다." }
            if (matches.isNotEmpty()) return Endpoint(addr.hostAddress.orEmpty(), port, AddressScope.THIS_DEVICE, matches.first().iface)
            val b = addr.address.map { it.toInt() and 255 }
            val lan = b.size == 4 && (b[0] == 10 || b[0] == 172 && b[1] in 16..31 || b[0] == 192 && b[1] == 168 || b[0] == 169 && b[1] == 254)
            require(allowManualLan && lan) { "현재 기기에 할당되지 않은 주소입니다. 인터넷 주소는 허용하지 않습니다." }
            return Endpoint(addr.hostAddress.orEmpty(), port, AddressScope.MANUAL_LAN)
        }
    }
}

internal object NumericAddress {
    fun parse(value: String): InetAddress {
        require(value.length in 2..45) { "숫자 IP 주소를 입력하세요." }
        if (':' in value) {
            // The colon and character checks force the Java numeric IPv6 parser; no hostname or DNS input is accepted.
            require(value.matches(Regex("[0-9A-Fa-f:]+")) && value.count { it == ':' } >= 2) { "IPv6 주소 형식을 확인하세요." }
            val parsed = runCatching { InetAddress.getByName(value) }.getOrNull()
            require(parsed is Inet6Address) { "IPv6 주소 형식을 확인하세요." }
            return parsed
        }
        val octets = value.split('.')
        require(octets.size == 4 && octets.all {
            it.matches(Regex("0|[1-9][0-9]{0,2}")) && (it.toIntOrNull() ?: 256) < 256
        }) { "IPv4 주소 형식을 확인하세요." }
        return InetAddress.getByAddress(octets.map { it.toInt().toByte() }.toByteArray())
    }
}

internal data class ConnectionPlan(val pairing: Endpoint?, val connection: Endpoint?) {
    fun eligible(candidate: Endpoint) = pairing?.port != candidate.port
}
