package com.directdrop.app

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

data class DiscoveredLanPeer(
    val name: String,
    val ip: String,
    val port: Int,
    val bands: String
)

/**
 * Local-network & Wi-Fi Direct interface UDP beacon/listener (port 47292).
 * Enables both Android Group Owners and Group Clients, as well as LAN peers,
 * to discover each other's reachable IPv4 address for TLS 1.3 transfers.
 */
class LanDiscoveryHelper(
    private val context: Context,
    private val onPeersUpdated: (List<DiscoveredLanPeer>) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var beaconJob: Job? = null
    private var listenJob: Job? = null
    private val peers = linkedMapOf<String, DiscoveredLanPeer>()

    fun start(deviceName: String, tlsPort: Int = 47291) {
        stop()
        val cap = BandCapabilityManager.probe(context)
        val localIps = cap.lan.localIps.toSet()

        listenJob = scope.launch {
            try {
                DatagramSocket(47292).use { sock ->
                    sock.broadcast = true
                    val buf = ByteArray(1536)
                    while (isActive) {
                        val pkt = DatagramPacket(buf, buf.size)
                        sock.receive(pkt)
                        val json = JSONObject(String(pkt.data, 0, pkt.length, Charsets.UTF_8))
                        if (json.optString("app") != "DirectDrop") continue
                        val ip = pkt.address?.hostAddress ?: continue
                        if (ip == "127.0.0.1" || localIps.contains(ip)) continue
                        val peer = DiscoveredLanPeer(
                            name = json.optString("name", "DirectDrop Peer").take(48),
                            ip = ip,
                            port = json.optInt("port", 47291),
                            bands = json.optString("bands", "")
                        )
                        synchronized(peers) { peers[ip] = peer }
                        onPeersUpdated(synchronized(peers) { peers.values.toList() })
                    }
                }
            } catch (_: Exception) {}
        }

        beaconJob = scope.launch {
            val payload = JSONObject()
                .put("app", "DirectDrop")
                .put("proto", 2)
                .put("name", deviceName)
                .put("port", tlsPort)
                .put("bands", "2.4G=${cap.wifi.band24.label},5G=${cap.wifi.band5.label}")
                .toString()
                .toByteArray(Charsets.UTF_8)
            while (isActive) {
                try {
                    DatagramSocket().use { ds ->
                        ds.broadcast = true
                        ds.send(DatagramPacket(payload, payload.size, InetAddress.getByName("255.255.255.255"), 47292))
                    }
                } catch (_: Exception) {}
                delay(3000L)
            }
        }
    }

    fun stop() {
        beaconJob?.cancel()
        listenJob?.cancel()
    }
}
