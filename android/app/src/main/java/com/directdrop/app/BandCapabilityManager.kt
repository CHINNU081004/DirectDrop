package com.directdrop.app

import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

enum class CapState(val label: String) {
    SUPPORTED("Supported"),
    UNSUPPORTED("Unsupported"),
    PERMISSION_REQUIRED("Permission required"),
    UNKNOWN("Unknown")
}

enum class ReachabilityState(val label: String) {
    NOT_TESTED("Not verified yet"),
    REACHABLE("Reachable"),
    UNREACHABLE("Unreachable")
}

data class WifiBandCapabilities(val band24: CapState, val band5: CapState)

data class WifiDirectCapabilities(
    val available: CapState,
    val band24: CapState,
    val band5: CapState
)

data class LanCapabilities(
    val available: CapState,
    val activeFrequencyMhz: Int,
    val linkSpeedMbps: Int,
    val localIps: List<String>
)

data class LocalBandCapabilities(
    val apiLevel: Int,
    val cpuArch: String,
    val wifi: WifiBandCapabilities,
    val wifiDirect: WifiDirectCapabilities,
    val lan: LanCapabilities,
    val usbHostSupported: Boolean,
    val usbAccessorySupported: Boolean
)

data class PeerCapabilities(
    val name: String = "Peer Device",
    val known: Boolean = false,
    val wifi: WifiBandCapabilities = WifiBandCapabilities(CapState.UNKNOWN, CapState.UNKNOWN),
    val wifiDirectAvailable: CapState = CapState.UNKNOWN,
    val lanAvailable: CapState = CapState.UNKNOWN,
    val activeFrequencyMhz: Int = 0
)

data class CompatibilityRow(val label: String, val localVal: String, val peerVal: String)

data class TransportScore(
    val transport: TransportMode,
    val score: Int,
    val available: Boolean,
    val isDirectRoute: Boolean,
    val requiresInternet: Boolean = false,
    val routeLabel: String,
    val reason: String
)

data class TransferCompatibilityReport(
    val recommendationHeadline: String,
    val recommendationReason: String,
    val activeBandLabel: String,
    val expectedPerformance: String,
    val missingDiagnostics: List<String>,
    val rows: List<CompatibilityRow>
)

object BandCapabilityManager {
    private const val PREFS_NAME = "directdrop_prefs"
    private const val KEY_BAND = "band_preference"

    fun loadSavedBand(context: Context): LiquidBandSelectorView.Band {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawIdx = prefs.getInt(KEY_BAND, 0)
        // Migrate legacy 6 GHz preference (ordinal 3) safely to Auto (0)
        val idx = if (rawIdx in 0..LiquidBandSelectorView.Band.entries.lastIndex) rawIdx else 0
        return LiquidBandSelectorView.Band.entries[idx]
    }

    fun saveBand(context: Context, band: LiquidBandSelectorView.Band) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_BAND, band.ordinal)
            .apply()
    }

    fun probe(context: Context): LocalBandCapabilities {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val hasP2pFeature = context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)
        val p2pPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }

        val sup5 = if (wm.is5GHzBandSupported) CapState.SUPPORTED else CapState.UNSUPPORTED
        @Suppress("DEPRECATION")
        val info = try { wm.connectionInfo } catch (_: Exception) { null }
        val freq = info?.frequency ?: 0
        val linkMbps = info?.linkSpeed ?: -1

        val ips = mutableListOf<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) a.hostAddress?.let { ips.add(it) }
                }
            }
        } catch (_: Exception) {}

        val p2pAvail = when {
            !hasP2pFeature -> CapState.UNSUPPORTED
            !p2pPerm -> CapState.PERMISSION_REQUIRED
            else -> CapState.SUPPORTED
        }

        return LocalBandCapabilities(
            apiLevel = Build.VERSION.SDK_INT,
            cpuArch = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown",
            wifi = WifiBandCapabilities(CapState.SUPPORTED, sup5),
            wifiDirect = WifiDirectCapabilities(
                available = p2pAvail,
                band24 = if (p2pAvail == CapState.SUPPORTED) CapState.SUPPORTED else p2pAvail,
                band5 = if (p2pAvail == CapState.SUPPORTED) sup5 else p2pAvail
            ),
            lan = LanCapabilities(
                available = if (ips.isNotEmpty()) CapState.SUPPORTED else CapState.UNSUPPORTED,
                activeFrequencyMhz = if (freq > 0) freq else 0,
                linkSpeedMbps = if (linkMbps > 0) linkMbps else 0,
                localIps = ips
            ),
            usbHostSupported = context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST),
            usbAccessorySupported = context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_ACCESSORY)
        )
    }

    fun activeBandLabel(mhz: Int): String = when (mhz) {
        in 2400..2500 -> "2.4 GHz ($mhz MHz)"
        in 5150..5900 -> "5 GHz ($mhz MHz)"
        else -> "Unknown / not reported"
    }

    fun probeTcpReachability(ip: String, port: Int, timeoutMs: Int = 1500): ReachabilityState {
        return try {
            Socket().use { it.connect(InetSocketAddress(ip, port), timeoutMs) }
            ReachabilityState.REACHABLE
        } catch (_: Exception) {
            ReachabilityState.UNREACHABLE
        }
    }

    fun compareAndRecommend(
        local: LocalBandCapabilities,
        peer: PeerCapabilities,
        transport: TransportMode,
        requestedBand: LiquidBandSelectorView.Band,
        lanReachability: ReachabilityState
    ): TransferCompatibilityReport {
        val activeLabel = activeBandLabel(local.lan.activeFrequencyMhz)
        val expectedPerf = if (transport == TransportMode.LAN && local.lan.linkSpeedMbps > 0) {
            val low = maxOf(1.0, (local.lan.linkSpeedMbps * 0.40) / 8.0)
            val high = maxOf(low, (local.lan.linkSpeedMbps * 0.65) / 8.0)
            "Link rate: ${local.lan.linkSpeedMbps} Mbps • Est. TCP: ~%.1f–%.1f MB/s".format(low, high)
        } else {
            "Measured speed shown once transfer starts."
        }

        fun peerStr(s: CapState) = if (peer.known) s.label else "Unknown"
        val rows = listOf(
            CompatibilityRow("2.4 GHz HW", local.wifi.band24.label, peerStr(peer.wifi.band24)),
            CompatibilityRow("5 GHz HW", local.wifi.band5.label, peerStr(peer.wifi.band5)),
            CompatibilityRow("Wi-Fi Direct", local.wifiDirect.available.label, peerStr(peer.wifiDirectAvailable)),
            CompatibilityRow("LAN Path", local.lan.available.label, lanReachability.label),
            CompatibilityRow("USB Host/Acc", "${if (local.usbHostSupported) "Host" else "No"}/${if (local.usbAccessorySupported) "Acc" else "No"}", "Peer USB")
        )

        val missing = mutableListOf<String>()
        if (local.wifiDirect.available == CapState.PERMISSION_REQUIRED) {
            missing.add("Nearby Wi-Fi / Location permission is required for Wi-Fi Direct discovery.")
        }
        if (requestedBand == LiquidBandSelectorView.Band.GHZ_5 && local.wifi.band5 != CapState.SUPPORTED) {
            missing.add("5 GHz is not supported by this adapter; select Auto or 2.4 GHz.")
        }

        val (headline, reason) = when (transport) {
            TransportMode.USB_CABLE ->
                "USB-C Cable Transfer (ECDH + AES-256-GCM)" to
                    "Connect a data-capable USB-C cable directly between both phones. Independent of Wi-Fi."
            TransportMode.LAN ->
                if (lanReachability == ReachabilityState.REACHABLE) {
                    "LAN Ready (TLS 1.3 + SAS)" to "Peer reachable on local network. Active link: $activeLabel."
                } else {
                    "LAN Transfer (TLS 1.3 + SAS)" to "Enter peer LAN IP and tap Verify to confirm local reachability."
                }
            TransportMode.LOCAL_HOTSPOT ->
                "Local Hotspot (TLS 1.3 • No internet relay)" to
                    "Creates a direct local-only Wi-Fi link without mobile data."
            TransportMode.WIFI_DIRECT ->
                "Wi-Fi Direct (${requestedBand.label})" to
                    if (requestedBand == LiquidBandSelectorView.Band.AUTO) "Prefers 5 GHz when supported; 2.4 GHz fallback for range."
                    else "Requests ${requestedBand.label} via Android WifiP2pConfig."
        }
        return TransferCompatibilityReport(headline, reason, activeLabel, expectedPerf, missing, rows)
    }

    fun buildLearnMoreSections(local: LocalBandCapabilities, report: TransferCompatibilityReport): List<Pair<String, String>> {
        val missingText = if (report.missingDiagnostics.isEmpty()) {
            "No missing capabilities detected (${report.recommendationHeadline})."
        } else {
            report.missingDiagnostics.joinToString("\n• ", prefix = "• ")
        }
        return listOf(
            "1. Understanding 2.4 GHz and 5 GHz" to
                "• 2.4 GHz: Better range and wall penetration, often more interference; practical for distant rooms.\n• 5 GHz: Higher potential throughput and channel capacity than congested 2.4 GHz, shorter range through walls.",
            "2. Wi-Fi Direct vs LAN vs USB Cable" to
                "• Wi-Fi Direct: Direct peer-to-peer wireless link (TLS 1.3 + SAS).\n• Local Hotspot: Local-only Wi-Fi link without mobile data.\n• LAN: Transfers over your existing local network (TLS 1.3 + SAS).\n• USB Cable: Direct USB-C cable transfer using Android Open Accessory (AOA) + ECDH AES-256-GCM + SAS.",
            "3. Current Device Summary" to
                "Wi-Fi HW: 2.4G=${local.wifi.band24.label}, 5G=${local.wifi.band5.label} • Wi-Fi Direct=${local.wifiDirect.available.label} • USB Host=${local.usbHostSupported} • USB Acc=${local.usbAccessorySupported}",
            "4. What Is Missing?" to missingText
        )
    }

    fun scoreTransports(
        local: LocalBandCapabilities,
        peer: PeerCapabilities,
        lanReachability: ReachabilityState,
        recentLanMbps: Double = 0.0,
        p2pFailures: Int = 0
    ): List<TransportScore> {
        val scores = mutableListOf<TransportScore>()

        val p2pAvail = local.wifiDirect.available == CapState.SUPPORTED &&
            (!peer.known || peer.wifiDirectAvailable != CapState.UNSUPPORTED)
        scores += TransportScore(
            transport = TransportMode.WIFI_DIRECT,
            score = if (p2pAvail) 85 + (if (local.wifi.band5 == CapState.SUPPORTED) 15 else 0) - minOf(50, p2pFailures * 25) else 0,
            available = p2pAvail,
            isDirectRoute = true,
            routeLabel = "Direct Wi-Fi (P2P)",
            reason = if (p2pAvail) "Direct peer-to-peer link without router hop" else "Wi-Fi Direct unavailable or missing permission"
        )

        val hsAvail = local.wifi.band24 == CapState.SUPPORTED
        scores += TransportScore(
            transport = TransportMode.LOCAL_HOTSPOT,
            score = if (hsAvail) 72 + (if (local.wifi.band5 == CapState.SUPPORTED) 10 else 0) else 0,
            available = hsAvail,
            isDirectRoute = true,
            routeLabel = "Local-Only Hotspot",
            reason = "Direct local hotspot without mobile data or internet"
        )

        val lanAvail = local.lan.available == CapState.SUPPORTED
        val lanBase = if (lanReachability == ReachabilityState.REACHABLE) 70 else 50
        val lanBonus = when {
            local.lan.linkSpeedMbps >= 400 || recentLanMbps >= 30.0 -> 20
            recentLanMbps in 0.01..5.0 -> -15
            else -> 0
        }
        scores += TransportScore(
            transport = TransportMode.LAN,
            score = if (lanAvail) lanBase + lanBonus else 0,
            available = lanAvail,
            isDirectRoute = false,
            routeLabel = "Local Network (LAN)",
            reason = if (lanAvail) "Existing local network (${local.lan.linkSpeedMbps} Mbps link)" else "No active LAN IP"
        )

        val usbAvail = local.usbHostSupported || local.usbAccessorySupported
        scores += TransportScore(
            transport = TransportMode.USB_CABLE,
            score = if (usbAvail) 60 else 0,
            available = usbAvail,
            isDirectRoute = true,
            routeLabel = "USB-C Cable (AOA)",
            reason = if (usbAvail) "Direct USB-C cable (ECDH + AES-256-GCM)" else "USB Host/Accessory unsupported"
        )

        return scores.sortedByDescending { it.score }
    }
}
