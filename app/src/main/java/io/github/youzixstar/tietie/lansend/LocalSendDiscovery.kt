package io.github.youzixstar.tietie.lansend

import io.github.youzixstar.tietie.quietly
import kotlinx.serialization.encodeToString
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketAddress
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LocalSend multicast discovery: announces this device to 224.0.0.167:53317
 * and reports announcements from peers. Peers answer announcements with an
 * HTTP /register request to the announcing device, which the manager handles.
 */
class LocalSendDiscovery(
    private val multicastPort: Int = LS_DEFAULT_PORT,
) {
    interface Listener {
        fun onAnnouncement(ip: String, info: LocalSendDeviceInfo)
    }

    private val running = AtomicBoolean(false)

    @Volatile
    private var socket: MulticastSocket? = null

    @Volatile
    private var group: InetAddress? = null

    @Volatile
    private var interfaces: List<NetworkInterface> = emptyList()

    @Volatile
    private var receiveThread: Thread? = null

    fun start(listener: Listener): Boolean {
        if (!running.compareAndSet(false, true)) return true
        val groupAddress = try {
            InetAddress.getByName(LS_MULTICAST_GROUP)
        } catch (_: Exception) {
            running.set(false)
            return false
        }
        val mcast = try {
            @Suppress("DEPRECATION")
            MulticastSocket(null as SocketAddress?)
        } catch (_: Exception) {
            running.set(false)
            return false
        }
        try {
            mcast.reuseAddress = true
            mcast.bind(InetSocketAddress(multicastPort))
            mcast.timeToLive = 1
            val candidates = findInterfaces()
            val joined = ArrayList<NetworkInterface>()
            for (ni in candidates) {
                try {
                    mcast.joinGroup(InetSocketAddress(groupAddress, multicastPort), ni)
                    joined.add(ni)
                } catch (_: Exception) {
                    // Unusable interface (e.g. cellular); discovery continues on the rest.
                }
            }
            if (joined.isEmpty()) {
                quietly { mcast.close() }
                running.set(false)
                return false
            }
            socket = mcast
            group = groupAddress
            interfaces = joined.toList()
            val thread = Thread({ receiveLoop(mcast, listener) }, "tietie-lansend-discovery")
            thread.isDaemon = true
            receiveThread = thread
            thread.start()
            return true
        } catch (_: Exception) {
            quietly { mcast.close() }
            running.set(false)
            return false
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        quietly { socket?.close() }
        socket = null
        interfaces = emptyList()
        receiveThread?.interrupt()
        receiveThread = null
    }

    fun announce(info: LocalSendDeviceInfo) {
        if (!running.get()) return
        val mcast = socket ?: return
        val target = group ?: return
        val payload = try {
            LocalSendJson.encodeToString(LocalSendDeviceInfo.serializer(), info.copy(announce = true))
                .toByteArray(Charsets.UTF_8)
        } catch (_: Exception) {
            return
        }
        for (ni in interfaces) {
            try {
                mcast.networkInterface = ni
                mcast.send(DatagramPacket(payload, payload.size, target, multicastPort))
            } catch (_: Exception) {
                // One interface failed; keep announcing on the others.
            }
        }
    }

    private fun receiveLoop(mcast: MulticastSocket, listener: Listener) {
        val buffer = ByteArray(65536)
        while (running.get()) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                mcast.receive(packet)
            } catch (_: Exception) {
                if (!running.get()) break
                continue
            }
            if (!running.get()) break
            val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
            val info = try {
                LocalSendJson.decodeFromString(LocalSendDeviceInfo.serializer(), text)
            } catch (_: Exception) {
                continue
            }
            val address = packet.address ?: continue
            val ip = try {
                LocalSendServer.normalizeIp(address.hostAddress ?: continue)
            } catch (_: Exception) {
                continue
            }
            try {
                listener.onAnnouncement(ip, info)
            } catch (_: Exception) {
                // A broken listener must not kill the receive loop.
            }
        }
    }

    private fun findInterfaces(): List<NetworkInterface> {
        val all = try {
            NetworkInterface.getNetworkInterfaces()
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        val result = ArrayList<NetworkInterface>()
        for (ni in Collections.list(all)) {
            try {
                if (!ni.isUp || ni.isLoopback || !ni.supportsMulticast()) continue
                val addresses = Collections.list(ni.inetAddresses)
                if (addresses.none { it is Inet4Address }) continue
                result.add(ni)
            } catch (_: Exception) {
                // Skip interfaces that disappear while enumerating.
            }
        }
        return result
    }
}
