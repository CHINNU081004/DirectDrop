package com.directdrop.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var homePage: View
    private lateinit var selectPage: View
    private lateinit var scanPage: View
    private lateinit var transferScreen: View
    private lateinit var learnMorePage: View

    private lateinit var statusText: TextView
    private lateinit var sasText: TextView
    private lateinit var selectionText: TextView
    private lateinit var browserPathText: TextView
    private lateinit var emptyBrowserText: TextView
    private lateinit var recentHistoryText: TextView
    private lateinit var transferScreenSummary: TextView
    private lateinit var transferFileListText: TextView
    private lateinit var transferScreenProgress: LiquidDropProgressView
    private lateinit var radarScanView: RadarScanView
    private lateinit var btnFolderUp: MaterialButton

    private lateinit var p2pController: WifiP2pController
    private lateinit var tlsReceiverServer: TlsReceiverServer
    private lateinit var lanDiscoveryHelper: LanDiscoveryHelper
    private lateinit var usbTransportManager: UsbTransportManager
    private lateinit var localHotspotManager: LocalHotspotManager
    private var connectionState: ConnectionState = ConnectionState.IDLE
    private lateinit var browserAdapter: BrowserAdapter
    private lateinit var deviceAdapter: DeviceAdapter
    private var selectedDevice: WifiP2pDevice? = null

    private var discoveredPeers: List<WifiP2pDevice> = emptyList()
    private var currentEntries: List<BrowserEntry> = emptyList()
    private var sortMode: Int = 0 // 0=Name, 1=Size, 2=Type
    private var activeCategoryId: String = "files"
    private val categoryScrollStates = mutableMapOf<String, android.os.Parcelable?>()
    private lateinit var browserRecyclerView: RecyclerView
    private val selectedMap = linkedMapOf<String, SelectedFile>()
    private val selectedIds = mutableSetOf<String>()
    private var currentDir: File = Environment.getExternalStorageDirectory()
    private var connectedHostIp: String? = null

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val denied = results.filterValues { !it }.keys
        if (denied.isNotEmpty()) {
            statusText.text = "Permission required: ${denied.joinToString()}"
        }
    }

    private fun updateSelectionCount() {
        selectionText.text = selectedMap.size.toString()
    }

    private fun showPage(target: View) {
        listOf(homePage, selectPage, scanPage, transferScreen, learnMorePage).forEach { page ->
            if (page == target) {
                page.alpha = 0f
                page.visibility = View.VISIBLE
                page.animate().alpha(1f).setDuration(220).start()
            } else {
                page.visibility = View.GONE
            }
        }
    }

    private fun applySortAndShow(list: List<BrowserEntry>) {
        currentEntries = list
        val sorted = when (sortMode) {
            1 -> list.sortedWith(compareBy<BrowserEntry>({ !it.isDirectory }, { -(it.selectedFile?.size ?: 0L) }))
            2 -> list.sortedWith(compareBy<BrowserEntry>({ !it.isDirectory }, { it.title.substringAfterLast('.', "").lowercase() }, { it.title.lowercase() }))
            else -> list.sortedWith(compareBy<BrowserEntry>({ !it.isDirectory }, { it.title.lowercase() }))
        }
        val query = findViewById<android.widget.EditText>(R.id.searchInput).text?.toString()?.trim().orEmpty()
        val filtered = if (query.isEmpty()) sorted else sorted.filter { it.title.contains(query, ignoreCase = true) }
        emptyBrowserText.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        browserAdapter.submitList(filtered)
        categoryScrollStates[activeCategoryId]?.let { state ->
            browserRecyclerView.layoutManager?.onRestoreInstanceState(state)
        }
    }

    private fun loadDirectory(dir: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
            return
        }
        currentDir = dir
        val root = Environment.getExternalStorageDirectory()
        val rel = dir.absolutePath.removePrefix(root.absolutePath).trimStart('/')
        browserPathText.text = if (rel.isEmpty()) "Internal Storage" else rel
        btnFolderUp.visibility = if (dir.absolutePath != root.absolutePath) View.VISIBLE else View.GONE
        lifecycleScope.launch(Dispatchers.IO) {
            val list = InAppFileManager.listDirectory(dir)
            withContext(Dispatchers.Main) { applySortAndShow(list) }
        }
    }

    private fun loadMediaCategory(title: String, loader: () -> List<SelectedFile>) {
        btnFolderUp.visibility = View.GONE
        browserPathText.text = title
        lifecycleScope.launch(Dispatchers.IO) {
            val entries = loader().map { sf ->
                BrowserEntry(
                    id = sf.uri.toString(),
                    title = sf.relativePath.substringAfterLast('/'),
                    subtitle = "%.2f MB".format(sf.size / (1024.0 * 1024.0)),
                    isDirectory = false,
                    selectedFile = sf
                )
            }
            withContext(Dispatchers.Main) { applySortAndShow(entries) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.supportedModes?.maxByOrNull { it.refreshRate }?.let { mode ->
                window.attributes = window.attributes.apply { preferredDisplayModeId = mode.modeId }
            }
        }
        setContentView(R.layout.activity_main)
        InAppFileManager.ensureHiddenIndexDir(this)

        homePage = findViewById(R.id.homePage)
        selectPage = findViewById(R.id.selectPage)
        scanPage = findViewById(R.id.scanPage)
        transferScreen = findViewById(R.id.transferScreen)
        learnMorePage = findViewById(R.id.learnMorePage)

        statusText = findViewById(R.id.statusText)
        sasText = findViewById(R.id.sasText)
        selectionText = findViewById(R.id.selectionText)
        browserPathText = findViewById(R.id.browserPathText)
        emptyBrowserText = findViewById(R.id.emptyBrowserText)
        recentHistoryText = findViewById(R.id.recentHistoryText)
        transferScreenSummary = findViewById(R.id.transferScreenSummary)
        transferFileListText = findViewById(R.id.transferFileListText)
        transferScreenProgress = findViewById(R.id.transferScreenProgress)
        radarScanView = findViewById(R.id.radarScanView)
        btnFolderUp = findViewById(R.id.btnFolderUp)

        val recycler: RecyclerView = findViewById(R.id.browserRecyclerView)
        browserRecyclerView = recycler
        recycler.layoutManager = LinearLayoutManager(this)
        browserAdapter = BrowserAdapter(
            context = this,
            scope = lifecycleScope,
            selectedIds = selectedIds,
            onFolderClick = { entry -> entry.file?.let { loadDirectory(it) } },
            onToggleItem = { entry, checked ->
                if (entry.isDirectory && entry.file != null) {
                    val files = InAppFileManager.collectDirectoryFiles(entry.file)
                    if (checked) {
                        files.forEach { selectedMap[it.relativePath] = it }
                    } else {
                        files.forEach { selectedMap.remove(it.relativePath) }
                    }
                } else if (entry.selectedFile != null) {
                    if (checked) selectedMap[entry.id] = entry.selectedFile
                    else selectedMap.remove(entry.id)
                }
                updateSelectionCount()
            }
        )
        recycler.adapter = browserAdapter

        val btnHomeSend: MaterialButton = findViewById(R.id.btnHomeSend)
        val btnHomeReceive: MaterialButton = findViewById(R.id.btnHomeReceive)
        val btnBackFromSelect: MaterialButton = findViewById(R.id.btnBackFromSelect)
        val btnProceedToScan: MaterialButton = findViewById(R.id.btnProceedToScan)
        val btnBackFromScan: MaterialButton = findViewById(R.id.btnBackFromScan)
        val btnBackToSetup: MaterialButton = findViewById(R.id.btnBackToSetup)

        val btnDiscover: MaterialButton = findViewById(R.id.btnDiscover)
        val btnConnect: MaterialButton = findViewById(R.id.btnConnect)
        val transportSelector: LiquidSegmentedSelectorView = findViewById(R.id.transportSelector)
        val bandSelector: LiquidBandSelectorView = findViewById(R.id.bandSelector)
        val bandStatusText: TextView = findViewById(R.id.bandStatusText)
        val bandWhyText: TextView = findViewById(R.id.bandWhyText)
        val expectedPerfText: TextView = findViewById(R.id.expectedPerfText)
        val compatComparisonText: TextView = findViewById(R.id.compatComparisonText)
        val lanIpInput: android.widget.EditText = findViewById(R.id.lanIpInput)
        val btnVerifyLan: MaterialButton = findViewById(R.id.btnVerifyLan)
        val btnConnectLan: MaterialButton = findViewById(R.id.btnConnectLan)
        val usbControlRow: View = findViewById(R.id.usbControlRow)
        val usbStatusText: TextView = findViewById(R.id.usbStatusText)
        val btnRetryUsb: MaterialButton = findViewById(R.id.btnRetryUsb)
        val hotspotControlRow: View = findViewById(R.id.hotspotControlRow)
        val hotspotStatusText: TextView = findViewById(R.id.hotspotStatusText)
        val btnToggleHotspot: MaterialButton = findViewById(R.id.btnToggleHotspot)
        val btnLearnMore: MaterialButton = findViewById(R.id.btnLearnMore)
        val btnBackFromLearnMore: MaterialButton = findViewById(R.id.btnBackFromLearnMore)
        val learnMoreBodyText: TextView = findViewById(R.id.learnMoreBodyText)

        localHotspotManager = LocalHotspotManager(this)
        var activeTransport = TransportMode.WIFI_DIRECT
        var lanReachability = ReachabilityState.NOT_TESTED
        var currentPeerCaps = PeerCapabilities()

        transportSelector.setSegments(
            listOf(
                LiquidSegmentedSelectorView.Segment("p2p", "Wi-Fi Direct"),
                LiquidSegmentedSelectorView.Segment("hotspot", "Hotspot"),
                LiquidSegmentedSelectorView.Segment("lan", "LAN"),
                LiquidSegmentedSelectorView.Segment("usb", "USB Cable")
            ),
            initialIndex = 0
        )

        fun refreshBandTelemetry(band: LiquidBandSelectorView.Band) {
            val cap = BandCapabilityManager.probe(this)
            val report = BandCapabilityManager.compareAndRecommend(cap, currentPeerCaps, activeTransport, band, lanReachability)
            val ranked = BandCapabilityManager.scoreTransports(cap, currentPeerCaps, lanReachability)
            val topScore = ranked.firstOrNull { it.available }
            val routeSuffix = if (topScore != null) " • Best: ${topScore.routeLabel} (No internet)" else ""
            bandStatusText.text = "${report.recommendationHeadline} • Active: ${report.activeBandLabel}$routeSuffix"
            bandWhyText.text = "Why this option? ${report.recommendationReason}"
            expectedPerfText.text = "Expected performance: ${report.expectedPerformance}"
            compatComparisonText.text = report.rows.joinToString("\n") {
                "${it.label.padEnd(13)} | You: ${it.localVal.padEnd(11)} | Peer: ${it.peerVal}"
            }
            learnMoreBodyText.text = BandCapabilityManager.buildLearnMoreSections(cap, report)
                .joinToString("\n\n") { (title, body) -> "$title\n$body" }
        }

        transportSelector.onSegmentSelected = { _, seg ->
            activeTransport = when (seg.id) {
                "hotspot" -> TransportMode.LOCAL_HOTSPOT
                "lan" -> TransportMode.LAN
                "usb" -> TransportMode.USB_CABLE
                else -> TransportMode.WIFI_DIRECT
            }
            usbControlRow.visibility = if (activeTransport == TransportMode.USB_CABLE) View.VISIBLE else View.GONE
            hotspotControlRow.visibility = if (activeTransport == TransportMode.LOCAL_HOTSPOT) View.VISIBLE else View.GONE
            bandSelector.visibility = if (activeTransport == TransportMode.USB_CABLE) View.GONE else View.VISIBLE
            if (activeTransport == TransportMode.USB_CABLE) {
                usbTransportManager.refreshUsbState()
            }
            refreshBandTelemetry(bandSelector.selectedBand)
        }

        btnToggleHotspot.setOnClickListener {
            if (localHotspotManager.state.value is HotspotState.Active) {
                localHotspotManager.stop()
                btnToggleHotspot.text = "Start Hotspot"
            } else {
                localHotspotManager.start()
            }
        }
        lifecycleScope.launch {
            localHotspotManager.state.collect { hs ->
                when (hs) {
                    is HotspotState.Idle -> {
                        hotspotStatusText.text = "Local-Only Hotspot idle (no mobile data used)"
                        btnToggleHotspot.text = "Start Hotspot"
                    }
                    is HotspotState.Starting -> hotspotStatusText.text = "Starting local-only hotspot..."
                    is HotspotState.Active -> {
                        val bandTag = if (hs.bandMhz >= 5000) "5 GHz" else "2.4 GHz"
                        hotspotStatusText.text = "Active ($bandTag): SSID=${hs.ssid} • Pass=${hs.passphrase}"
                        btnToggleHotspot.text = "Stop"
                        lanDiscoveryHelper.start("${Build.MANUFACTURER} ${Build.MODEL}", 47291)
                    }
                    is HotspotState.Failed -> {
                        hotspotStatusText.text = hs.reason
                        btnToggleHotspot.text = "Retry"
                    }
                }
            }
        }

        btnLearnMore.setOnClickListener {
            refreshBandTelemetry(bandSelector.selectedBand)
            showPage(learnMorePage)
        }
        btnBackFromLearnMore.setOnClickListener { showPage(scanPage) }

        val savedBand = BandCapabilityManager.loadSavedBand(this)
        bandSelector.setBand(savedBand, notify = false)
        refreshBandTelemetry(savedBand)
        bandSelector.onBandChanged = { band ->
            BandCapabilityManager.saveBand(this, band)
            refreshBandTelemetry(band)
        }

        btnVerifyLan.setOnClickListener {
            val ip = lanIpInput.text?.toString()?.trim().orEmpty()
            if (ip.isEmpty()) {
                statusText.text = "Enter peer LAN IP first to verify reachability."
                return@setOnClickListener
            }
            statusText.text = "Checking LAN reachability to $ip:47291..."
            lifecycleScope.launch(Dispatchers.IO) {
                val res = BandCapabilityManager.probeTcpReachability(ip, 47291)
                withContext(Dispatchers.Main) {
                    lanReachability = res
                    statusText.text = "LAN check ($ip:47291): ${res.label}"
                    refreshBandTelemetry(bandSelector.selectedBand)
                }
            }
        }

        btnConnectLan.setOnClickListener {
            val ip = lanIpInput.text?.toString()?.trim().orEmpty()
            if (ip.isEmpty()) {
                statusText.text = "Enter peer LAN IP (e.g. 192.168.1.42) for TLS 1.3 LAN transfer."
                return@setOnClickListener
            }
            connectedHostIp = ip
            activeTransport = TransportMode.LAN
            transportSelector.setSelectedIndex(1, notify = false)
            connectionState = ConnectionState.CONNECTING
            statusText.text = "LAN target: $ip:47291 (TLS 1.3 + SAS)"
            lifecycleScope.launch(Dispatchers.IO) {
                val res = BandCapabilityManager.probeTcpReachability(ip, 47291)
                withContext(Dispatchers.Main) {
                    lanReachability = res
                    connectionState = if (res == ReachabilityState.REACHABLE) ConnectionState.CONNECTED else ConnectionState.FAILED
                    statusText.text = "LAN ($ip): ${res.label}"
                    refreshBandTelemetry(bandSelector.selectedBand)
                }
            }
        }

        val deviceRecycler: RecyclerView = findViewById(R.id.deviceRecyclerView)
        deviceRecycler.layoutManager = LinearLayoutManager(this)
        deviceAdapter = DeviceAdapter { dev ->
            selectedDevice = dev
            activeTransport = TransportMode.WIFI_DIRECT
            connectionState = ConnectionState.CONNECTION_REQUESTED
            val band = when (bandSelector.selectedBand) {
                LiquidBandSelectorView.Band.GHZ_24 -> WifiP2pConfig.GROUP_OWNER_BAND_2GHZ
                LiquidBandSelectorView.Band.GHZ_5 -> WifiP2pConfig.GROUP_OWNER_BAND_5GHZ
                else -> WifiP2pConfig.GROUP_OWNER_BAND_AUTO
            }
            p2pController.connectToPeer(dev, band)
        }
        deviceRecycler.adapter = deviceAdapter
        val categorySelector: LiquidSegmentedSelectorView = findViewById(R.id.categorySelector)
        val btnSort: MaterialButton = findViewById(R.id.btnSort)
        val btnSelectAll: MaterialButton = findViewById(R.id.btnSelectAll)
        val btnViewMode: MaterialButton = findViewById(R.id.btnViewMode)
        val searchInput: android.widget.EditText = findViewById(R.id.searchInput)
        val homeTabSelector: LiquidSegmentedSelectorView = findViewById(R.id.homeTabSelector)
        val shareActionsContainer: View = findViewById(R.id.shareActionsContainer)
        val btnTransfer: MaterialButton = findViewById(R.id.btnTransfer)

        homeTabSelector.setSegments(
            listOf(
                LiquidSegmentedSelectorView.Segment("share", "Share"),
                LiquidSegmentedSelectorView.Segment("history", "History")
            ),
            initialIndex = 0
        )
        homeTabSelector.onSegmentSelected = { _, seg ->
            shareActionsContainer.visibility = if (seg.id == "share") View.VISIBLE else View.GONE
        }

        categorySelector.setSegments(
            listOf(
                LiquidSegmentedSelectorView.Segment("files", "Files"),
                LiquidSegmentedSelectorView.Segment("images", "Images"),
                LiquidSegmentedSelectorView.Segment("videos", "Videos"),
                LiquidSegmentedSelectorView.Segment("audio", "Audio"),
                LiquidSegmentedSelectorView.Segment("apps", "Apps")
            ),
            initialIndex = 0
        )

        btnViewMode.setOnClickListener {
            browserAdapter.isGridMode = !browserAdapter.isGridMode
            if (browserAdapter.isGridMode) {
                btnViewMode.text = "List"
                recycler.layoutManager = androidx.recyclerview.widget.GridLayoutManager(this, 3)
            } else {
                btnViewMode.text = "Grid"
                recycler.layoutManager = LinearLayoutManager(this)
            }
            recycler.adapter = browserAdapter
        }

        searchInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                applySortAndShow(currentEntries)
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })

        btnSelectAll.setOnClickListener {
            val nonDirs = currentEntries.filter { !it.isDirectory && it.selectedFile != null }
            val allSelected = nonDirs.isNotEmpty() && nonDirs.all { selectedIds.contains(it.id) }
            if (allSelected) {
                nonDirs.forEach {
                    selectedIds.remove(it.id)
                    selectedMap.remove(it.id)
                }
            } else {
                nonDirs.forEach {
                    selectedIds.add(it.id)
                    selectedMap[it.id] = it.selectedFile!!
                }
            }
            updateSelectionCount()
            applySortAndShow(currentEntries)
        }

        btnSort.setOnClickListener {
            sortMode = (sortMode + 1) % 3
            btnSort.text = when (sortMode) {
                1 -> "Sort: Size"
                2 -> "Sort: Type"
                else -> "Sort: Name"
            }
            applySortAndShow(currentEntries)
        }

        btnHomeSend.setOnClickListener {
            showPage(selectPage)
            categorySelector.setSelectedIndex(0, notify = false)
            activeCategoryId = "files"
            loadDirectory(currentDir)
        }
        btnHomeReceive.setOnClickListener {
            showPage(scanPage)
            if (hasRequiredPermissions()) {
                radarScanView.setScanning(true)
                p2pController.discoverPeers()
            } else {
                requestRuntimePermissions()
            }
        }
        btnBackFromSelect.setOnClickListener { showPage(homePage) }
        btnFolderUp.setOnClickListener {
            currentDir.parentFile?.let { loadDirectory(it) }
        }
        btnProceedToScan.setOnClickListener {
            if (selectedMap.isEmpty()) {
                browserPathText.text = "Select at least 1 item first"
                return@setOnClickListener
            }
            showPage(scanPage)
            if (hasRequiredPermissions()) {
                radarScanView.setScanning(true)
                p2pController.discoverPeers()
            }
        }
        btnBackFromScan.setOnClickListener { showPage(selectPage) }
        btnBackToSetup.setOnClickListener { showPage(homePage) }

        var categoryLoadSeq = 0L
        categorySelector.onSegmentSelected = { _, seg ->
            categoryScrollStates[activeCategoryId] = browserRecyclerView.layoutManager?.onSaveInstanceState()
            activeCategoryId = seg.id
            val seq = ++categoryLoadSeq
            emptyBrowserText.visibility = View.GONE
            browserAdapter.submitList(emptyList())
            when (seg.id) {
                "files" -> loadDirectory(currentDir)
                "images" -> {
                    btnFolderUp.visibility = View.GONE
                    browserPathText.text = "Images"
                    lifecycleScope.launch(Dispatchers.IO) {
                        val entries = MediaBrowser.queryImages(this@MainActivity, 200).map { sf ->
                            BrowserEntry(
                                id = sf.uri.toString(),
                                title = sf.relativePath.substringAfterLast('/'),
                                subtitle = "%.2f MB".format(sf.size / (1024.0 * 1024.0)),
                                isDirectory = false,
                                selectedFile = sf
                            )
                        }
                        withContext(Dispatchers.Main) { if (seq == categoryLoadSeq) applySortAndShow(entries) }
                    }
                }
                "videos" -> {
                    btnFolderUp.visibility = View.GONE
                    browserPathText.text = "Videos"
                    lifecycleScope.launch(Dispatchers.IO) {
                        val entries = MediaBrowser.queryVideos(this@MainActivity, 200).map { sf ->
                            BrowserEntry(
                                id = sf.uri.toString(),
                                title = sf.relativePath.substringAfterLast('/'),
                                subtitle = "%.2f MB".format(sf.size / (1024.0 * 1024.0)),
                                isDirectory = false,
                                selectedFile = sf
                            )
                        }
                        withContext(Dispatchers.Main) { if (seq == categoryLoadSeq) applySortAndShow(entries) }
                    }
                }
                "audio" -> {
                    btnFolderUp.visibility = View.GONE
                    browserPathText.text = "Audio"
                    lifecycleScope.launch(Dispatchers.IO) {
                        val entries = MediaBrowser.queryAudio(this@MainActivity, 200).map { sf ->
                            BrowserEntry(
                                id = sf.uri.toString(),
                                title = sf.relativePath.substringAfterLast('/'),
                                subtitle = "%.2f MB".format(sf.size / (1024.0 * 1024.0)),
                                isDirectory = false,
                                selectedFile = sf
                            )
                        }
                        withContext(Dispatchers.Main) { if (seq == categoryLoadSeq) applySortAndShow(entries) }
                    }
                }
                "apps" -> {
                    btnFolderUp.visibility = View.GONE
                    browserPathText.text = "Installed Apps"
                    lifecycleScope.launch(Dispatchers.IO) {
                        val apps = InAppFileManager.listInstalledAppsWithIcons(this@MainActivity)
                        withContext(Dispatchers.Main) { if (seq == categoryLoadSeq) applySortAndShow(apps) }
                    }
                }
            }
        }

        val showSasDialog: (String, String, (Boolean) -> Unit) -> Unit = { peerName, sasCode, respond ->
            runOnUiThread {
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("Confirm Pairing")
                    .setMessage("Device '$peerName' wants to send files.\n\nVerification Code: $sasCode\n\nAccept this transfer?")
                    .setPositiveButton("Accept") { _, _ -> respond(true) }
                    .setNegativeButton("Reject") { _, _ -> respond(false) }
                    .setCancelable(false)
                    .show()
            }
        }

        tlsReceiverServer = TlsReceiverServer(
            context = this,
            onSasPrompt = showSasDialog,
            onProgress = { verified, total, currentFile, mbps ->
                runOnUiThread {
                    val pct = if (total > 0) (verified * 100) / total else 0
                    transferScreenProgress.progress = pct
                    val speedStr = if (mbps > 0.01) " (%.2f MB/s)".format(mbps) else ""
                    transferScreenSummary.text = "Receiving $verified/$total — $currentFile$speedStr"
                    if (total > 0) recentHistoryText.text = "Last received: $verified/$total ($currentFile)"
                }
            },
            onStatus = { msg -> runOnUiThread { statusText.text = msg } }
        ).also { it.start(47291) }

        lanDiscoveryHelper = LanDiscoveryHelper(this) { peers ->
            runOnUiThread {
                val first = peers.firstOrNull()
                if (first != null && connectedHostIp == null) {
                    connectedHostIp = first.ip
                    lanIpInput.setText(first.ip)
                    statusText.text = "Discovered peer ${first.name} (${first.ip})"
                }
            }
        }.also { it.start("${Build.MANUFACTURER} ${Build.MODEL}", 47291) }

        usbTransportManager = UsbTransportManager(
            context = this,
            onSasPrompt = showSasDialog,
            onProgress = { verified, total, currentFile, mbps ->
                runOnUiThread {
                    val pct = if (total > 0) (verified * 100) / total else 0
                    transferScreenProgress.progress = pct
                    val speedStr = if (mbps > 0.01) " (%.2f MB/s)".format(mbps) else ""
                    transferScreenSummary.text = "USB: $verified/$total — $currentFile$speedStr"
                }
            }
        )
        btnRetryUsb.setOnClickListener { usbTransportManager.refreshUsbState() }

        lifecycleScope.launch {
            usbTransportManager.usbState.collect { st ->
                val detail = usbTransportManager.statusDetail.value
                usbStatusText.text = "${st.label}: $detail"
                if (activeTransport == TransportMode.USB_CABLE) {
                    statusText.text = "${st.label}: $detail"
                }
            }
        }

        p2pController = WifiP2pController(
            this,
            onPeersChanged = { peers ->
                discoveredPeers = peers
                if (peers.isNotEmpty()) {
                    radarScanView.setScanning(false)
                    connectionState = ConnectionState.DEVICE_FOUND
                }
                deviceAdapter.submitList(peers)
                statusText.text = if (peers.isEmpty()) "No devices found yet." else "Found ${peers.size} device(s) — tap to connect"
            },
            onGroupConnected = { goIp, isGo ->
                radarScanView.setScanning(false)
                connectionState = ConnectionState.CONNECTED
                if (!isGo && goIp.isNotEmpty()) {
                    connectedHostIp = goIp
                    statusText.text = "Wi-Fi Direct Connected (Peer GO=$goIp)"
                } else {
                    // When this phone is Group Owner, restart LAN beacon on P2P interface so Group Client is discovered
                    lanDiscoveryHelper.start("${Build.MANUFACTURER} ${Build.MODEL}", 47291)
                    statusText.text = "Wi-Fi Direct Group Owner ready — waiting for peer IP or incoming transfer"
                }
            },
            onStatus = { msg -> statusText.text = msg }
        )

        requestRuntimePermissions()

        btnDiscover.setOnClickListener {
            if (hasRequiredPermissions()) {
                connectionState = ConnectionState.DISCOVERING
                radarScanView.setScanning(true)
                p2pController.discoverPeers()
            } else {
                connectionState = ConnectionState.AWAITING_PERMISSION
                requestRuntimePermissions()
            }
        }
        btnConnect.setOnClickListener {
            val band = when (bandSelector.selectedBand) {
                LiquidBandSelectorView.Band.GHZ_24 -> WifiP2pConfig.GROUP_OWNER_BAND_2GHZ
                LiquidBandSelectorView.Band.GHZ_5 -> WifiP2pConfig.GROUP_OWNER_BAND_5GHZ
                else -> WifiP2pConfig.GROUP_OWNER_BAND_AUTO
            }
            val target = selectedDevice ?: discoveredPeers.firstOrNull()
            target?.let {
                connectionState = ConnectionState.CONNECTING
                p2pController.connectToPeer(it, band)
            } ?: run { statusText.text = "No peers discovered yet. Use LAN IP if on same network." }
        }

        lifecycleScope.launch {
            TransferService.state.collect { st ->
                if (st.sasCode != null) {
                    sasText.visibility = View.VISIBLE
                    sasText.text = "SAS Code: ${st.sasCode}"
                }
                val pct = if (st.total > 0) (st.verified * 100) / st.total else 0
                transferScreenProgress.progress = pct
                val summary = if (st.error != null) {
                    "Error: ${st.error}"
                } else if (st.totalBytes > 0L) {
                    val sentMb = st.bytesTransferred / (1024.0 * 1024.0)
                    val totMb = st.totalBytes / (1024.0 * 1024.0)
                    "Verified ${st.verified}/${st.total} • %.1f / %.1f MB • %.2f MB/s • ETA %ds"
                        .format(sentMb, totMb, st.averageMbps, st.etaSeconds)
                } else {
                    "Verified ${st.verified}/${st.total} — ${st.currentFile}"
                }
                transferScreenSummary.text = summary
                if (st.total > 0) {
                    recentHistoryText.text = "Last job: ${st.verified}/${st.total} verified (${st.currentFile})"
                }
                val items = selectedMap.values.toList()
                transferFileListText.text = items.mapIndexed { idx, f ->
                    val mb = f.size / (1024.0 * 1024.0)
                    val mark = if (idx < st.verified) "✓" else if (idx == st.verified && st.running) "⏳" else "•"
                    "$mark ${f.relativePath} (%.2f MB)".format(mb)
                }.joinToString("\n")
            }
        }

        btnTransfer.setOnClickListener {
            val files = selectedMap.values.toList()
            if (files.isEmpty()) {
                statusText.text = "Select items first."
                return@setOnClickListener
            }
            val devId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "android"
            val devName = "${Build.MANUFACTURER} ${Build.MODEL}"

            if (activeTransport == TransportMode.USB_CABLE) {
                if (usbTransportManager.usbState.value != UsbState.READY) {
                    statusText.text = "USB channel not ready (${usbTransportManager.usbState.value.label})."
                    return@setOnClickListener
                }
                showPage(transferScreen)
                usbTransportManager.sendFilesOverUsb(files, devId, devName)
                return@setOnClickListener
            }

            val host = connectedHostIp ?: run {
                statusText.text = "Connect via Wi-Fi Direct or LAN first."
                return@setOnClickListener
            }
            connectionState = ConnectionState.TRANSFERRING
            showPage(transferScreen)
            TransferService.startTransfer(
                this,
                host = host,
                deviceId = devId,
                deviceName = devName,
                files = files
            )
        }
    }

    override fun onResume() {
        super.onResume()
        p2pController.register()
        usbTransportManager.register()
    }

    override fun onPause() {
        super.onPause()
        p2pController.unregister()
        usbTransportManager.unregister()
    }

    override fun onDestroy() {
        tlsReceiverServer.stop()
        lanDiscoveryHelper.stop()
        localHotspotManager.stop()
        usbTransportManager.closeSession()
        super.onDestroy()
    }

    private fun requiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.NEARBY_WIFI_DEVICES,
                Manifest.permission.POST_NOTIFICATIONS,
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_AUDIO
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun hasRequiredPermissions(): Boolean {
        return requiredPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestRuntimePermissions() {
        permLauncher.launch(requiredPermissions())
    }
}
