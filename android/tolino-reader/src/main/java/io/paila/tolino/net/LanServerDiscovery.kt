package io.paila.tolino.net

import android.content.Context
import android.net.wifi.WifiManager
import io.paila.tolino.core.DiscoveryProtocol
import io.paila.tolino.core.ServerDiscoverer
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/**
 * Discovers the PAILA Tolino LAN server on the local Wi-Fi via UDP broadcast
 * and verifies possession of the shared reader token via HMAC-SHA256 before trusting the host.
 */
class LanServerDiscovery(
    context: Context,
    private val discoveryPort: Int = DiscoveryProtocol.DEFAULT_PORT,
    private val timeoutMs: Int = 1_800
) : ServerDiscoverer {

    private val appContext = context.applicationContext

    override fun discover(token: String): String? {
        if (token.isBlank()) return null

        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = try {
            wifi?.createMulticastLock("paila_tolino_discovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            null
        }

        return try {
            runUdpDiscovery(wifi, token)
        } catch (_: Exception) {
            null
        } finally {
            try {
                if (lock?.isHeld == true) lock.release()
            } catch (_: Exception) {
                // ignore
            }
        }
    }

    private fun runUdpDiscovery(wifi: WifiManager?, token: String): String? {
        val targets = collectBroadcastAddresses(wifi)
        if (targets.isEmpty()) return null

        val nonce = DiscoveryProtocol.generateNonce()
        val probe = DiscoveryProtocol.buildProbe(nonce)
        val recvBuf = ByteArray(512)

        DatagramSocket().use { socket ->
            socket.broadcast = true
            socket.soTimeout = 400

            val startMs = System.currentTimeMillis()
            var nextSendAtMs = startMs
            var sends = 0

            while (System.currentTimeMillis() - startMs < timeoutMs) {
                val now = System.currentTimeMillis()
                if (sends < 2 && now >= nextSendAtMs) {
                    for (addr in targets) {
                        try {
                            socket.send(DatagramPacket(probe, probe.size, addr, discoveryPort))
                        } catch (_: Exception) {
                            // Try remaining broadcast targets
                        }
                    }
                    sends += 1
                    nextSendAtMs = now + 600L
                }

                val packet = DatagramPacket(recvBuf, recvBuf.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val senderIp = packet.address?.hostAddress ?: continue
                val payload = packet.data.copyOf(packet.length)
                val verified = DiscoveryProtocol.verifyReply(payload, senderIp, nonce, token)
                if (verified != null) return verified
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun collectBroadcastAddresses(wifi: WifiManager?): List<InetAddress> {
        val seen = LinkedHashSet<String>()
        val out = ArrayList<InetAddress>()

        fun addAddr(addr: InetAddress?) {
            if (addr is Inet4Address) {
                val host = addr.hostAddress ?: return
                if (seen.add(host)) out.add(addr)
            }
        }

        // 1. Subnet broadcast from Android WifiManager DHCP info
        try {
            val dhcp = wifi?.dhcpInfo
            if (dhcp != null && dhcp.ipAddress != 0 && dhcp.netmask != 0) {
                val bcast = (dhcp.ipAddress and dhcp.netmask) or dhcp.netmask.inv()
                val bytes = byteArrayOf(
                    (bcast and 0xFF).toByte(),
                    ((bcast ushr 8) and 0xFF).toByte(),
                    ((bcast ushr 16) and 0xFF).toByte(),
                    ((bcast ushr 24) and 0xFF).toByte()
                )
                addAddr(InetAddress.getByAddress(bytes))
            }
        } catch (_: Exception) {
            // ignore
        }

        // 2. Broadcast addresses from active non-loopback interfaces
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                for (ifa in nif.interfaceAddresses) {
                    addAddr(ifa.broadcast)
                }
            }
        } catch (_: Exception) {
            // ignore
        }

        // 3. Limited broadcast fallback
        try {
            addAddr(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
            // ignore
        }

        return out
    }
}
