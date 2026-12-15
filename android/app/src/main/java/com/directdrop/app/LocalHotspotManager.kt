package com.directdrop.app

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

sealed class HotspotState {
    data object Idle : HotspotState()
    data object Starting : HotspotState()
    data class Active(val ssid: String, val passphrase: String, val bandMhz: Int) : HotspotState()
    data class Failed(val reason: String) : HotspotState()
}

/**
 * Explicit, user-initiated Local-Only Hotspot fallback using public WifiManager.startLocalOnlyHotspot.
 * Creates a direct local Wi-Fi link without internet sharing or mobile data relay.
 */
class LocalHotspotManager(context: Context) {
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null

    private val _state = MutableStateFlow<HotspotState>(HotspotState.Idle)
    val state: StateFlow<HotspotState> = _state

    @SuppressLint("MissingPermission")
    fun start() {
        if (reservation != null) return
        _state.value = HotspotState.Starting
        try {
            wifiManager.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                    reservation = res
                    val (ssid, pass, bandMhz) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val cfg = res.softApConfiguration
                        val has5G = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            cfg.channels.indexOfKey(SoftApConfiguration.BAND_5GHZ) >= 0
                        } else {
                            false
                        }
                        val approxMhz = if (has5G) 5180 else 2437
                        Triple(cfg.ssid ?: "DirectDrop-AP", cfg.passphrase ?: "", approxMhz)
                    } else {
                        @Suppress("DEPRECATION")
                        val cfg = res.wifiConfiguration
                        Triple(cfg?.SSID ?: "DirectDrop-AP", cfg?.preSharedKey ?: "", 0)
                    }
                    _state.value = HotspotState.Active(ssid, pass, bandMhz)
                }

                override fun onStopped() {
                    reservation = null
                    _state.value = HotspotState.Idle
                }

                override fun onFailed(reason: Int) {
                    reservation = null
                    val msg = when (reason) {
                        ERROR_NO_CHANNEL -> "No Wi-Fi channel available for Local Hotspot."
                        ERROR_TETHERING_DISALLOWED -> "Hotspot disallowed by device policy."
                        ERROR_INCOMPATIBLE_MODE -> "Incompatible Wi-Fi mode active."
                        else -> "Local Hotspot failed (code $reason). Check Nearby Devices / Location permission."
                    }
                    _state.value = HotspotState.Failed(msg)
                }
            }, Handler(Looper.getMainLooper()))
        } catch (e: SecurityException) {
            _state.value = HotspotState.Failed("Permission required to start Local Hotspot: ${e.message}")
        } catch (e: Exception) {
            _state.value = HotspotState.Failed("Local Hotspot error: ${e.message}")
        }
    }

    fun stop() {
        try { reservation?.close() } catch (_: Exception) {}
        reservation = null
        _state.value = HotspotState.Idle
    }
}
