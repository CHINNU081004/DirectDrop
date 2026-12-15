package com.directdrop.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Real USB-C-to-USB-C transport using public Android USB Host & Android Open Accessory (AOA) APIs.
 *
 * Role & protocol notes:
 * - Phone A (Host) negotiates AOA (control transfers 51/52/53) and claims bulk IN/OUT endpoints
 *   on VID 0x18D1 / PID 0x2D00..0x2D01.
 * - Phone B (Accessory) receives ACTION_USB_ACCESSORY_ATTACHED and opens ParcelFileDescriptor streams.
 * - Both sides establish an authenticated ECDH P-256 + AES-256-GCM session (UsbCryptoSession) with
 *   6-digit SAS confirmation and SHA-256 per-file verification.
 * - Does not fall back silently to Wi-Fi/LAN when USB mode is selected.
 */
class UsbTransportManager(
    private val context: Context,
    private val onSasPrompt: (deviceName: String, sas: String, respond: (Boolean) -> Unit) -> Unit,
    private val onProgress: (verified: Int, total: Int, currentFile: String, mbps: Double) -> Unit
) {
    companion object {
        private const val ACTION_USB_PERMISSION = "com.directdrop.app.USB_PERMISSION"
        private const val AOA_VID = 0x18D1
        private const val AOA_PID_ACCESSORY = 0x2D00
        private const val AOA_PID_ADB = 0x2D01
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _usbState = MutableStateFlow(UsbState.CABLE_NOT_DETECTED)
    val usbState: StateFlow<UsbState> = _usbState

    private val _statusDetail = MutableStateFlow("Connect a data-capable USB-C cable between both phones.")
    val statusDetail: StateFlow<String> = _statusDetail

    private var activeSession: UsbCryptoSession? = null
    private var activeConnection: UsbDeviceConnection? = null
    private var activePfd: ParcelFileDescriptor? = null
    private var ioJob: Job? = null

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED,
                UsbManager.ACTION_USB_ACCESSORY_ATTACHED -> refreshUsbState()
                UsbManager.ACTION_USB_DEVICE_DETACHED,
                UsbManager.ACTION_USB_ACCESSORY_DETACHED -> closeSession(UsbState.DISCONNECTED, "USB cable disconnected.")
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted) refreshUsbState()
                    else updateState(UsbState.PERMISSION_REQUIRED, "USB permission denied. Tap Retry USB to grant access.")
                }
            }
        }
    }

    fun register() {
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(UsbManager.ACTION_USB_ACCESSORY_ATTACHED)
            addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
            addAction(ACTION_USB_PERMISSION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(usbReceiver, filter)
        }
        refreshUsbState()
    }

    fun unregister() {
        try { context.unregisterReceiver(usbReceiver) } catch (_: Exception) {}
    }

    fun supportsUsbHost(): Boolean = context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)
    fun supportsUsbAccessory(): Boolean = context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_ACCESSORY)

    fun refreshUsbState() {
        updateState(UsbState.CHECKING_COMPATIBILITY, "Checking USB Host & Accessory roles...")
        if (!supportsUsbHost() && !supportsUsbAccessory()) {
            updateState(UsbState.UNSUPPORTED_COMBINATION, "Device lacks both USB Host and USB Accessory features.")
            return
        }

        val accessory = usbManager.accessoryList?.firstOrNull {
            it.manufacturer == "DirectDrop" && it.model == "DirectDropUSB"
        }
        if (accessory != null) {
            handleAccessory(accessory)
            return
        }

        val devices = usbManager.deviceList.values.toList()
        if (devices.isEmpty()) {
            updateState(UsbState.CABLE_NOT_DETECTED, "No USB peer detected. Ensure cable supports data and one phone acts as Host.")
            return
        }

        val dev = devices.first()
        if (!usbManager.hasPermission(dev)) {
            updateState(UsbState.PERMISSION_REQUIRED, "Requesting USB permission for ${dev.productName ?: "USB peer"}...")
            val pi = PendingIntent.getBroadcast(
                context, 0, Intent(ACTION_USB_PERMISSION).setPackage(context.packageName),
                PendingIntent.FLAG_MUTABLE
            )
            usbManager.requestPermission(dev, pi)
            return
        }

        scope.launch { openHostDevice(dev) }
    }

    private fun handleAccessory(acc: UsbAccessory) {
        if (!usbManager.hasPermission(acc)) {
            updateState(UsbState.PERMISSION_REQUIRED, "Requesting USB Accessory permission...")
            val pi = PendingIntent.getBroadcast(
                context, 1, Intent(ACTION_USB_PERMISSION).setPackage(context.packageName),
                PendingIntent.FLAG_MUTABLE
            )
            usbManager.requestPermission(acc, pi)
            return
        }
        ioJob?.cancel()
        ioJob = scope.launch {
            try {
                updateState(UsbState.ESTABLISHING_CHANNEL, "Opening AOA accessory data channel...")
                val pfd = usbManager.openAccessory(acc) ?: run {
                    updateState(UsbState.ROLE_UNAVAILABLE, "Failed to open USB accessory file descriptor.")
                    return@launch
                }
                activePfd = pfd
                val session = UsbCryptoSession(FileInputStream(pfd.fileDescriptor), FileOutputStream(pfd.fileDescriptor))
                updateState(UsbState.AUTHENTICATING, "Authenticating ECDH P-256 + AES-256-GCM USB session...")
                val sas = session.performHandshake(isInitiator = false)
                activeSession = session
                updateState(UsbState.READY, "USB Accessory ready (SAS: $sas). Waiting to receive files...")
                runReceiverLoop(session, sas)
            } catch (e: Exception) {
                closeSession(UsbState.FAILED, "USB accessory error: ${e.message}")
            }
        }
    }

    private fun openHostDevice(dev: UsbDevice) {
        try {
            updateState(UsbState.ESTABLISHING_CHANNEL, "Checking AOA support on ${dev.productName ?: "USB device"}...")
            val conn = usbManager.openDevice(dev) ?: run {
                updateState(UsbState.ROLE_UNAVAILABLE, "Unable to open USB device connection.")
                return
            }
            activeConnection = conn

            if (dev.vendorId == AOA_VID && (dev.productId == AOA_PID_ACCESSORY || dev.productId == AOA_PID_ADB)) {
                val (iface, epIn, epOut) = findBulkEndpoints(dev) ?: run {
                    updateState(UsbState.UNSUPPORTED_COMBINATION, "AOA bulk IN/OUT endpoints not found.")
                    return
                }
                if (!conn.claimInterface(iface, true)) {
                    updateState(UsbState.ROLE_UNAVAILABLE, "Failed to claim USB AOA interface.")
                    return
                }
                val rawIn = UsbBulkInputStream(conn, epIn)
                val rawOut = UsbBulkOutputStream(conn, epOut)
                val session = UsbCryptoSession(rawIn, rawOut)
                updateState(UsbState.AUTHENTICATING, "Authenticating ECDH P-256 + AES-256-GCM USB session...")
                val sas = session.performHandshake(isInitiator = true)
                activeSession = session
                updateState(UsbState.READY, "USB Host connected (SAS: $sas). Ready to transfer.")
                return
            }

            // Initiate AOA negotiation on connected Android device
            val verBuf = ByteArray(2)
            val protoVer = conn.controlTransfer(0xC0, 51, 0, 0, verBuf, 2, 1500)
            if (protoVer < 0) {
                updateState(
                    UsbState.UNSUPPORTED_COMBINATION,
                    "Connected USB device did not respond to Android Open Accessory (AOA). Phone-to-phone USB-C role negotiation may be restricted by OEM firmware."
                )
                conn.close()
                return
            }
            sendAoaString(conn, 0, "DirectDrop")
            sendAoaString(conn, 1, "DirectDropUSB")
            sendAoaString(conn, 2, "DirectDrop USB-C Direct Transfer")
            sendAoaString(conn, 3, "1.5")
            sendAoaString(conn, 4, "https://github.com/CHINNU081004/DirectDrop")
            sendAoaString(conn, 5, "DD-USB-15")
            conn.controlTransfer(0x40, 53, 0, 0, null, 0, 1500)
            conn.close()
            updateState(UsbState.WAITING_FOR_PEER, "Sent AOA switch request; waiting for peer phone to re-enumerate...")
        } catch (e: Exception) {
            closeSession(UsbState.FAILED, "USB Host negotiation failed: ${e.message}")
        }
    }

    fun sendFilesOverUsb(files: List<SelectedFile>, deviceId: String, deviceName: String) {
        val session = activeSession ?: run {
            updateState(UsbState.FAILED, "USB channel not ready. Connect cable and wait for Ready state.")
            return
        }
        scope.launch {
            try {
                updateState(UsbState.TRANSFERRING, "Sending ${files.size} file(s) over encrypted USB channel...")
                session.sendEncryptedFrame(
                    Protocol.MSG_HELLO,
                    JSONObject().put("deviceId", deviceId).put("deviceName", deviceName).toString().toByteArray()
                )
                session.readEncryptedFrame()

                val manifest = JSONArray()
                files.forEach { manifest.put(JSONObject().put("relativePath", it.relativePath).put("size", it.size)) }
                session.sendEncryptedFrame(Protocol.MSG_MANIFEST, JSONObject().put("files", manifest).toString().toByteArray())
                session.readEncryptedFrame()

                var verified = 0
                val buf = ByteArray(16 * 1024)
                val startNs = System.nanoTime()
                var bytesSent = 0L

                for (f in files) {
                    val sha = computeSha256(f.uri)
                    session.sendEncryptedFrame(
                        Protocol.MSG_FILE_START,
                        JSONObject().put("relativePath", f.relativePath).put("size", f.size).put("sha256", sha).toString().toByteArray()
                    )
                    session.readEncryptedFrame()

                    context.contentResolver.openInputStream(f.uri)?.use { stream ->
                        var offset = 0L
                        while (true) {
                            val n = stream.read(buf)
                            if (n <= 0) break
                            val payload = ByteBuffer.allocate(8 + n).order(ByteOrder.BIG_ENDIAN).putLong(offset).put(buf, 0, n).array()
                            session.sendEncryptedFrame(Protocol.MSG_FILE_CHUNK, payload)
                            offset += n
                            bytesSent += n
                            val mbps = (bytesSent / (1024.0 * 1024.0)) / maxOf(0.05, (System.nanoTime() - startNs) / 1_000_000_000.0)
                            onProgress(verified, files.size, f.relativePath, mbps)
                        }
                    }
                    session.sendEncryptedFrame(Protocol.MSG_FILE_END, JSONObject().toString().toByteArray())
                    val (_, ackBytes) = session.readEncryptedFrame()
                    if (!JSONObject(String(ackBytes)).optBoolean("ok", false)) {
                        throw IllegalStateException("Receiver rejected integrity check for ${f.relativePath}")
                    }
                    verified++
                    onProgress(verified, files.size, f.relativePath, 0.0)
                }
                session.sendEncryptedFrame(Protocol.MSG_JOB_COMPLETE, JSONObject().toString().toByteArray())
                updateState(UsbState.COMPLETED, "USB transfer complete: $verified/${files.size} verified.")
            } catch (e: Exception) {
                updateState(UsbState.FAILED, "USB send failed: ${e.message}")
            }
        }
    }

    private fun runReceiverLoop(session: UsbCryptoSession, sas: String) {
        val lock = Object()
        var accepted = false
        var decided = false
        onSasPrompt("USB Peer", sas) { ok ->
            synchronized(lock) { accepted = ok; decided = true; lock.notifyAll() }
        }
        synchronized(lock) {
            val deadline = System.currentTimeMillis() + 60_000L
            while (!decided && System.currentTimeMillis() < deadline) lock.wait(400L)
        }
        if (!accepted) {
            closeSession(UsbState.FAILED, "USB pairing rejected.")
            return
        }
        var verified = 0
        var totalFiles = 0
        val startNs = System.nanoTime()
        var totalBytesRecv = 0L
        var activePart: java.io.File? = null
        try {
            while (true) {
                val (type, payload) = session.readEncryptedFrame()
                if (type == Protocol.MSG_HELLO) {
                    session.sendEncryptedFrame(Protocol.MSG_HELLO_ACK, JSONObject().put("ok", true).toString().toByteArray())
                } else if (type == Protocol.MSG_MANIFEST) {
                    totalFiles = JSONObject(String(payload)).optJSONArray("files")?.length() ?: 0
                    session.sendEncryptedFrame(Protocol.MSG_MANIFEST_ACK, JSONObject().put("ok", true).toString().toByteArray())
                } else if (type == Protocol.MSG_FILE_START) {
                    val meta = JSONObject(String(payload))
                    val rawRel = meta.optString("relativePath", "usb_file").replace('\\', '/').trimStart('/')
                    if (rawRel.isEmpty() || rawRel.contains("..") || rawRel.contains('\u0000')) {
                        session.sendEncryptedFrame(Protocol.MSG_FILE_ACK, JSONObject().put("ok", false).put("error", "Invalid path").toString().toByteArray())
                        continue
                    }
                    val expectedSize = meta.optLong("size", -1L)
                    val expectedSha = meta.optString("sha256", "")
                    val rootDir = java.io.File(context.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS), "DirectDrop").apply { mkdirs() }
                    val dest = java.io.File(rootDir, rawRel).canonicalFile
                    if (!dest.path.startsWith(rootDir.canonicalPath + java.io.File.separator) || expectedSize < 0L || rootDir.usableSpace < expectedSize + 1024L * 1024L) {
                        session.sendEncryptedFrame(Protocol.MSG_FILE_ACK, JSONObject().put("ok", false).put("error", "Path or storage rejected").toString().toByteArray())
                        continue
                    }
                    dest.parentFile?.mkdirs()
                    val tmp = java.io.File(dest.parentFile, ".${dest.name}.part")
                    activePart = tmp
                    session.sendEncryptedFrame(Protocol.MSG_FILE_ACK, JSONObject().put("offset", 0L).toString().toByteArray())
                    val md = MessageDigest.getInstance("SHA-256")
                    var received = 0L
                    FileOutputStream(tmp).use { fos ->
                        while (true) {
                            val (ft, fp) = session.readEncryptedFrame()
                            if (ft == Protocol.MSG_FILE_CHUNK && fp.size > 8) {
                                val dataLen = fp.size - 8
                                fos.write(fp, 8, dataLen)
                                md.update(fp, 8, dataLen)
                                received += dataLen
                                totalBytesRecv += dataLen
                                val mbps = (totalBytesRecv / (1024.0 * 1024.0)) / maxOf(0.05, (System.nanoTime() - startNs) / 1_000_000_000.0)
                                onProgress(verified, totalFiles, dest.name, mbps)
                            } else if (ft == Protocol.MSG_FILE_END) {
                                break
                            }
                        }
                    }
                    val actualSha = md.digest().joinToString("") { "%02x".format(it) }
                    val ok = (received == expectedSize) && (expectedSha.isEmpty() || actualSha.equals(expectedSha, ignoreCase = true))
                    if (ok) {
                        var finalDest = dest
                        var idx = 1
                        while (finalDest.exists()) {
                            val ext = if (dest.extension.isNotEmpty()) ".${dest.extension}" else ""
                            finalDest = java.io.File(dest.parentFile, "${dest.nameWithoutExtension} ($idx)$ext")
                            idx++
                        }
                        if (!tmp.renameTo(finalDest)) {
                            tmp.copyTo(finalDest, overwrite = true)
                            tmp.delete()
                        }
                        activePart = null
                        verified++
                        session.sendEncryptedFrame(Protocol.MSG_FILE_ACK, JSONObject().put("ok", true).toString().toByteArray())
                        onProgress(verified, totalFiles, finalDest.name, 0.0)
                    } else {
                        tmp.delete()
                        activePart = null
                        session.sendEncryptedFrame(Protocol.MSG_FILE_ACK, JSONObject().put("ok", false).toString().toByteArray())
                    }
                } else if (type == Protocol.MSG_JOB_COMPLETE) {
                    updateState(UsbState.COMPLETED, "USB transfer verified ($verified/$totalFiles) and saved.")
                    break
                }
            }
        } catch (e: Exception) {
            activePart?.delete()
            throw e
        }
    }

    private fun computeSha256(uri: android.net.Uri): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(128 * 1024)
        context.contentResolver.openInputStream(uri)?.use { s ->
            while (true) {
                val n = s.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sendAoaString(conn: UsbDeviceConnection, index: Int, str: String) {
        val bytes = str.toByteArray(Charsets.UTF_8)
        conn.controlTransfer(0x40, 52, 0, index, bytes, bytes.size, 1000)
    }

    private fun findBulkEndpoints(dev: UsbDevice): Triple<UsbInterface, UsbEndpoint, UsbEndpoint>? {
        for (i in 0 until dev.interfaceCount) {
            val iface = dev.getInterface(i)
            var epIn: UsbEndpoint? = null
            var epOut: UsbEndpoint? = null
            for (e in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN) epIn = ep else epOut = ep
                }
            }
            if (epIn != null && epOut != null) return Triple(iface, epIn, epOut)
        }
        return null
    }

    fun closeSession(newState: UsbState = UsbState.DISCONNECTED, detail: String = "Disconnected") {
        ioJob?.cancel()
        activeSession = null
        try { activeConnection?.close() } catch (_: Exception) {}
        try { activePfd?.close() } catch (_: Exception) {}
        activeConnection = null
        activePfd = null
        updateState(newState, detail)
    }

    private fun updateState(s: UsbState, detail: String) {
        _usbState.value = s
        _statusDetail.value = detail
    }

    private class UsbBulkInputStream(
        private val conn: UsbDeviceConnection,
        private val epIn: UsbEndpoint
    ) : InputStream() {
        private val buf = ByteArray(16384)
        private var pos = 0
        private var len = 0

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n <= 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, reqLen: Int): Int {
            if (pos >= len) {
                val r = conn.bulkTransfer(epIn, buf, buf.size, 15000)
                if (r <= 0) throw IOException("USB bulk read timeout/disconnect ($r)")
                pos = 0
                len = r
            }
            val copy = minOf(reqLen, len - pos)
            System.arraycopy(buf, pos, b, off, copy)
            pos += copy
            return copy
        }
    }

    private class UsbBulkOutputStream(
        private val conn: UsbDeviceConnection,
        private val epOut: UsbEndpoint
    ) : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            var written = 0
            while (written < len) {
                val chunk = minOf(16384, len - written)
                val slice = b.copyOfRange(off + written, off + written + chunk)
                val r = conn.bulkTransfer(epOut, slice, chunk, 15000)
                if (r <= 0) throw IOException("USB bulk write failed ($r)")
                written += r
            }
        }
    }
}
