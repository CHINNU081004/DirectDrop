package com.directdrop.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.Executors

class DirectDropProtocolAndCapabilityTest {

    @Test
    fun usbCryptoSession_ecdhAesGcmHandshakeAndEncryptedFrameRoundTrip() {
        val aToBOut = PipedOutputStream()
        val aToBIn = PipedInputStream(aToBOut, 65536)
        val bToAOut = PipedOutputStream()
        val bToAIn = PipedInputStream(bToAOut, 65536)

        val hostSession = UsbCryptoSession(bToAIn, aToBOut)
        val accSession = UsbCryptoSession(aToBIn, bToAOut)

        val pool = Executors.newFixedThreadPool(2)
        val fHost = pool.submit<String> { hostSession.performHandshake(isInitiator = true) }
        val fAcc = pool.submit<String> { accSession.performHandshake(isInitiator = false) }
        val sasHost = fHost.get()
        val sasAcc = fAcc.get()
        assertEquals(6, sasHost.length)
        assertEquals(sasHost, sasAcc)

        val payload = "DirectDrop-USB-Payload-v1.5.0".toByteArray()
        hostSession.sendEncryptedFrame(Protocol.MSG_HELLO, payload)
        val (type, decoded) = accSession.readEncryptedFrame()
        assertEquals(Protocol.MSG_HELLO, type)
        assertEquals(String(payload), String(decoded))
        pool.shutdown()
    }

    @Test
    fun bandCapabilityManager_distinguishesTransportsAndMissingPermissions() {
        val local = LocalBandCapabilities(
            apiLevel = 35,
            cpuArch = "arm64-v8a",
            wifi = WifiBandCapabilities(CapState.SUPPORTED, CapState.SUPPORTED),
            wifiDirect = WifiDirectCapabilities(CapState.PERMISSION_REQUIRED, CapState.PERMISSION_REQUIRED, CapState.PERMISSION_REQUIRED),
            lan = LanCapabilities(CapState.SUPPORTED, 5180, 866, listOf("192.168.1.25")),
            usbHostSupported = true,
            usbAccessorySupported = true
        )
        val peer = PeerCapabilities()

        val p2pReport = BandCapabilityManager.compareAndRecommend(
            local, peer, TransportMode.WIFI_DIRECT, LiquidBandSelectorView.Band.GHZ_5, ReachabilityState.NOT_TESTED
        )
        assertTrue(p2pReport.missingDiagnostics.any { it.contains("permission", ignoreCase = true) })

        val lanReport = BandCapabilityManager.compareAndRecommend(
            local, peer, TransportMode.LAN, LiquidBandSelectorView.Band.GHZ_5, ReachabilityState.REACHABLE
        )
        assertTrue(lanReport.recommendationHeadline.contains("LAN Ready"))
        assertTrue(lanReport.expectedPerformance.contains("866 Mbps"))

        val usbReport = BandCapabilityManager.compareAndRecommend(
            local, peer, TransportMode.USB_CABLE, LiquidBandSelectorView.Band.AUTO, ReachabilityState.NOT_TESTED
        )
        assertTrue(usbReport.recommendationHeadline.contains("USB-C Cable Transfer"))
        assertNotEquals(TransportMode.WIFI_DIRECT.label, usbReport.recommendationHeadline)
    }

    @Test
    fun stateMachines_haveDistinctExplicitStates() {
        assertEquals(12, ConnectionState.entries.size)
        assertEquals(13, UsbState.entries.size)
        assertEquals(4, TransportMode.entries.size)
        assertEquals(3, LiquidBandSelectorView.Band.entries.size)
    }

    @Test
    fun transportScoring_prefersDirect5GHzAndFallsBackCleanly() {
        val local = LocalBandCapabilities(
            apiLevel = 35,
            cpuArch = "arm64-v8a",
            wifi = WifiBandCapabilities(CapState.SUPPORTED, CapState.SUPPORTED),
            wifiDirect = WifiDirectCapabilities(CapState.SUPPORTED, CapState.SUPPORTED, CapState.SUPPORTED),
            lan = LanCapabilities(CapState.SUPPORTED, 2412, 72, listOf("192.168.1.25")),
            usbHostSupported = true,
            usbAccessorySupported = true
        )
        val peer = PeerCapabilities(known = true, wifi = WifiBandCapabilities(CapState.SUPPORTED, CapState.SUPPORTED), wifiDirectAvailable = CapState.SUPPORTED, lanAvailable = CapState.SUPPORTED)
        val ranked = BandCapabilityManager.scoreTransports(local, peer, ReachabilityState.REACHABLE, recentLanMbps = 2.5, p2pFailures = 0)
        assertEquals(TransportMode.WIFI_DIRECT, ranked.first().transport)
        assertTrue(ranked.first().isDirectRoute)

        val fallback = BandCapabilityManager.scoreTransports(local, peer, ReachabilityState.REACHABLE, recentLanMbps = 35.0, p2pFailures = 2)
        assertEquals(TransportMode.LAN, fallback.first().transport)
    }
}
