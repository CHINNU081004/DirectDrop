# DirectDrop v1.6.0

High-performance, verified, native **Wi-Fi Direct**, **Local-Only Hotspot**, **LAN (TLS 1.3)**, and **USB-C Cable (AOA + ECDH AES-256-GCM)** file-transfer system between Android (API 29–36) and Linux Desktop (C++20 + Qt 6).

## What's New in v1.6.0 — Universal High-Speed Direct Transfer Engine
- **High-Throughput TLS 1.3 Streaming Pipeline** (`desktop/TlsClient.hpp`, `desktop/TlsServer.cpp`, `android/.../ProtocolClient.kt`, `android/.../TransferService.kt`):
  - Enabled socket `LowDelayOption` (`TCP_NODELAY`) and `2 MiB` send/receive socket buffers on both Desktop and Android.
  - Eliminated per-chunk heap allocations using reusable pre-allocated chunk/frame buffers, configurable chunk sizes (`256 KiB` / `1 MiB` / `4 MiB`), and `8 MiB` write-queue backpressure guards.
  - Throttled UI/notification progress emissions (`150 ms` Desktop, `250 ms` Android metrics, `500 ms` Android notification) with live `MB/s` and `ETA` telemetry.
  - **Measured Loopback TLS 1.3 Benchmark** (`32 MiB` payload via `DirectDropTests::testTransportScoringAndTlsThroughputBenchmark`):
    - `256 KiB` chunks: `52.1173 MB/s` (`614 ms`)
    - `1024 KiB` (`1 MiB`) chunks: `55.1724 MB/s` (`580 ms`)
    - `4096 KiB` (`4 MiB`) chunks: `33.5782 MB/s` (`953 ms`)
- **Capability-Driven Transport Scoring (`TransportScore`)** (`desktop/AdaptiveWifiPolicy.hpp`, `android/.../BandCapabilityManager.kt`):
  - Ranks local transports (`WIFI_DIRECT`, `LOCAL_HOTSPOT`, `LAN`, `USB_CABLE`) using 5 GHz capability, verified local reachability, link rate, recent throughput (`MB/s`), and failure history—never silently falling back to an internet relay.
- **Explicit Local-Only Hotspot Mode on Android** (`android/.../LocalHotspotManager.kt`, `MainActivity.kt`):
  - Added user-initiated `WifiManager.startLocalOnlyHotspot` (`Hotspot` transport tab) displaying generated SSID, passphrase, and band (API 33+ `SoftApConfiguration.BAND_5GHZ` check) when Wi-Fi Direct P2P is unavailable, without consuming mobile data.

## What's New in v1.5.0
- **Android-to-Android Connection & Transfer Repair**:
  - Added [TlsReceiverServer.kt](android/app/src/main/java/com/directdrop/app/TlsReceiverServer.kt) (TLS 1.3 receiver on port `47291` with AndroidKeyStore ECDSA cert, SAS pairing prompt, path-traversal guard, streaming SHA-256 verification, and atomic `.part` writes) so both phones can receive as well as send.
  - Added [LanDiscoveryHelper.kt](android/app/src/main/java/com/directdrop/app/LanDiscoveryHelper.kt) and [ConnectionState.kt](android/app/src/main/java/com/directdrop/app/ConnectionState.kt) so Wi-Fi Direct Group Owners and Group Clients resolve each other's reachable IPv4 address reliably.
- **Native USB-C-to-USB-C Transfer (`USB Cable` Mode)**:
  - Implemented [UsbTransportManager.kt](android/app/src/main/java/com/directdrop/app/UsbTransportManager.kt) (Android Open Accessory AOA 2.0 Host + Accessory role negotiation) secured by [UsbCryptoSession.kt](android/app/src/main/java/com/directdrop/app/UsbCryptoSession.kt) (**ECDH P-256 + HKDF-SHA256 + AES-256-GCM + 6-digit SAS**), independent of Wi-Fi/LAN.
- **Transport & UI Cleanup**:
  - Removed obsolete `6 GHz` selection and `Through Wi-Fi Router` mode across Android and Desktop; retained `Auto | 2.4 GHz | 5 GHz` for Wi-Fi Direct and `LAN`.
  - Removed redundant technical labels (`Liquid Glass`, `Wi-Fi Direct` sidebar clutter).
- **Automated Release Workflow**: Added [.github/workflows/release.yml](.github/workflows/release.yml) triggered by `v*` tags.

## What's New in v1.4.1
- **Four-Option Liquid-Glass Band Selector (`Auto | 2.4 GHz | 5 GHz | 6 GHz`)**:
  - Extended `LiquidBandSelector` (desktop) and `LiquidBandSelectorView` (Android) to all 4 options with persistent preference storage (`QSettings` / `SharedPreferences`).
- **Central Capability Detection & Honest Band Negotiation** (`desktop/AdaptiveWifiPolicy.hpp`, `android/.../BandCapabilityManager.kt`):
  - Probes real local capabilities (`iw list` + `iw dev <iface> link` on Linux; `WifiManager.is5GHzBandSupported` / `is6GHzBandSupported` / `WifiInfo.frequency` on Android API 30+).
  - Distinguishes adapter support, transport band-control exposure, requested preference, and verified active frequency. Never silently overwrites manual preferences or fakes unsupported bands.
- **Secure Local-Network Fallback** (`desktop/LanDiscovery.hpp`, `desktop/MainWindow.cpp`, `android/.../MainActivity.kt`):
  - Adds UDP local-network peer discovery (`47292`) and manual IP:Port TLS 1.3 + SAS pairing fallback when Wi-Fi Direct is unavailable or when transferring over an existing 5 GHz / 6 GHz router link.
- **GitHub Actions CI**: Added `.github/workflows/ci.yml` for Linux Desktop (CMake + CTest) and Android APK builds.

## Compatibility Matrix

| Platform | Architecture | Transports | Band Detection | Manual Band Control | Build / Test Status |
| :--- | :--- | :--- | :--- | :--- | :--- |
| Linux Desktop (Ubuntu/Debian/Fedora/Arch) | x86_64 (ARM64 source-ready) | Wi-Fi Direct (NM D-Bus), Secure LAN (TLS 1.3) | `iw list` (2.4/5/6 GHz) & `iw dev link` | Auto + Secure LAN telemetry (NM P2P delegates channel to `wpa_supplicant`) | Built & CTest verified on x86_64 |
| Android (API 29–36) | ARM64 / ARMv7 | Wi-Fi Direct (`WifiP2pManager`), Secure LAN (TLS 1.3) | `is5GHzBandSupported`, `is6GHzBandSupported` (API 30+), `WifiInfo.frequency` | `Auto`, `2.4 GHz`, `5 GHz` via `WifiP2pConfig`; `6 GHz` via Secure LAN over 6 GHz AP | Built & verified on Realme P3 Pro (`RMX5032`, Android 16) |

## What's New in v1.3.1
- **Desktop Button Sizing & Responsive Wrapping** (`desktop/FlowLayout.hpp`, `desktop/FileManagerWidget.cpp`, `desktop/MainWindow.cpp`):
  - Replaced rigid single-row toolbars with `FlowLayout` and `QSizePolicy::Minimum` so every button label (`Select All`, `Clear`, `Preview`, `New Folder`, `Rename`, `Delete`, `Add to Queue`, `Send Queued →`, `Connect Device →`, `Connect Selected`) fits cleanly at `1366×768` and narrower (`780×560`) widths without clipping.
- **Movable Liquid-Glass Category Selector on Android** (`android/.../LiquidSegmentedSelectorView.kt`, `MainActivity.kt`, `activity_main.xml`):
  - Replaced emoji-only category tabs with a spring-animated translucent liquid-glass segmented selector (`Files`, `Images`, `Videos`, `Audio`, `Apps`) featuring horizontal scroll support, velocity stretch, reduced-motion support, per-category scroll preservation, and empty-state feedback.
- **Universal Liquid Glass Design Tokens**:
  - Unified `LiquidSegmentedSelector` (`desktop/LiquidSegmentedSelector.hpp`) across File Manager tabs and Adaptive Wi-Fi band selection on desktop, and `LiquidSegmentedSelectorView` + `LiquidGlassTokens` across Home tabs, File Selection categories, and neutral glass buttons on Android.

## What's New in v1.3.0
- **Native Desktop File Manager** (`desktop/FileManagerWidget.hpp`, `desktop/FileManagerWidget.cpp`):
  - **Images**, **Files**, and **Folders** segmented tabs inside the Files workspace.
  - Background directory enumeration (`QtConcurrent`), lazy thumbnail loading with a 250-item `QCache`, Grid/List toggle, hidden-files toggle, Search, Sort (Name/Size/Type/Date), Filter (All/Images/Videos/Documents/Archives), Volume switcher (Home/Downloads/Pictures/Mounted drives), and in-app Preview.
  - Safe local operations (**New Folder**, **Rename**, **Delete** with explicit confirmation and symlink guard) kept strictly separate from **copy-only** sending via the DirectDrop Send Queue.
- **Adaptive Wi-Fi Band & Capability Policy** (`desktop/AdaptiveWifiPolicy.hpp`, `android/.../WifiP2pController.kt`):
  - Probes real local adapter capabilities (`iw list` on Linux, `WifiManager.is5GHzBandSupported` on Android).
  - **Auto (Recommended)** prefers 5 GHz when supported and falls back to 2.4 GHz on unsupported/failed links; **2.4 GHz (Range)** and **5 GHz (Speed)** remain user-selectable.
- **Complete Liquid-Glass Consistency**: Transparent neutral glass lenses, subtle depth shadows, fixed soft top-edge sheen, and restrained rim highlights across all desktop and mobile screens (no moving interior hotspot).

## Build & Install

### Linux Desktop
```bash
cmake -S desktop -B desktop/build -G Ninja
cmake --build desktop/build --parallel
ctest --test-dir desktop/build --output-on-failure
sudo apt install "./releases/directdrop_1.5.0_amd64.deb"
```

### Android
```bash
cd android
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Release Artifacts (`releases/`)
- `directdrop_1.5.0_amd64.deb` (earlier versions preserved)
- `directdrop-1.5.0-debug.apk` (earlier versions preserved)
- `SHA256SUMS.txt`

## Known Limitations
- Wi-Fi Direct operates on a negotiated single group channel; simultaneous dual-band aggregation (2.4 GHz + 5 GHz combined) is not implemented.
- On Linux, NetworkManager's `wifi-p2p` D-Bus profile delegates channel negotiation to `wpa_supplicant` rather than forcing a fixed channel from client D-Bus properties.
- Optical refraction remains a layered transparent-glass approximation.
