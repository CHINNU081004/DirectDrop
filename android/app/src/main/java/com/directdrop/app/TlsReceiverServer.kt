package com.directdrop.app

import android.content.Context
import android.os.Environment
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.security.auth.x500.X500Principal

/**
 * TLS 1.3 receiver server for Android (port 47291).
 * Enables Android-to-Android and Desktop-to-Android incoming transfers with
 * SAS pairing confirmation, path-traversal protection, streaming SHA-256
 * verification, and atomic `.part` file writes.
 */
class TlsReceiverServer(
    private val context: Context,
    private val onSasPrompt: (deviceName: String, sas: String, respond: (Boolean) -> Unit) -> Unit,
    private val onProgress: (verified: Int, total: Int, currentFile: String, mbps: Double) -> Unit,
    private val onStatus: (String) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: SSLServerSocket? = null
    private var acceptJob: Job? = null

    fun start(port: Int = 47291): Boolean {
        if (serverSocket != null && !serverSocket!!.isClosed) return true
        return try {
            val ctx = createTlsContext()
            val srv = ctx.serverSocketFactory.createServerSocket(port, 8, InetAddress.getByName("0.0.0.0")) as SSLServerSocket
            srv.enabledProtocols = arrayOf("TLSv1.3")
            serverSocket = srv
            acceptJob = scope.launch {
                onStatus("Receiver listening on port $port (TLS 1.3)")
                while (isActive && !srv.isClosed) {
                    val sock = try { srv.accept() as SSLSocket } catch (_: Exception) { break }
                    launch { handleClient(sock) }
                }
            }
            true
        } catch (e: Exception) {
            onStatus("Receiver start warning: ${e.message}")
            false
        }
    }

    fun stop() {
        acceptJob?.cancel()
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    private fun createTlsContext(): SSLContext {
        val alias = "DirectDropReceiverTls"
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!ks.containsAlias(alias)) {
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            val now = Date()
            val exp = Date(now.time + 365L * 24 * 60 * 60 * 1000)
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setCertificateSubject(X500Principal("CN=DirectDrop"))
                .setCertificateSerialNumber(BigInteger.valueOf(System.currentTimeMillis()))
                .setCertificateNotBefore(now)
                .setCertificateNotAfter(exp)
                .build()
            kpg.initialize(spec)
            kpg.generateKeyPair()
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, null)
        }
        return SSLContext.getInstance("TLSv1.3").apply {
            init(kmf.keyManagers, null, SecureRandom())
        }
    }

    private fun handleClient(sock: SSLSocket) {
        var partFile: File? = null
        try {
            sock.soTimeout = 30000
            sock.startHandshake()
            val inp = DataInputStream(BufferedInputStream(sock.inputStream, 256 * 1024))
            val out = DataOutputStream(BufferedOutputStream(sock.outputStream, 256 * 1024))

            val (helloType, helloBytes) = readFrame(inp)
            if (helloType != Protocol.MSG_HELLO) return
            val helloJson = JSONObject(String(helloBytes))
            val peerName = helloJson.optString("deviceName", "Peer Device").take(64)
            sendJson(out, Protocol.MSG_HELLO_ACK, JSONObject().put("ok", true))

            val (pairType, pairBytes) = readFrame(inp)
            if (pairType != Protocol.MSG_PAIR_REQUEST) return
            val nonce = JSONObject(String(pairBytes)).optString("nonce", "")
            val sasBytes = MessageDigest.getInstance("SHA-256").digest("$peerName:$nonce".toByteArray())
            val sasCode = "%06d".format((ByteBuffer.wrap(sasBytes, 0, 4).int and 0x7FFFFFFF) % 1_000_000)

            sendJson(out, Protocol.MSG_PAIR_CHALLENGE, JSONObject().put("sas", sasCode))
            val accepted = waitForPairingDecision(peerName, sasCode)
            if (!accepted) {
                sendJson(out, Protocol.MSG_PAIR_CONFIRM, JSONObject().put("ok", false))
                sock.close()
                return
            }
            sendJson(out, Protocol.MSG_PAIR_CONFIRM, JSONObject().put("ok", true))

            val (manType, manBytes) = readFrame(inp)
            if (manType != Protocol.MSG_MANIFEST) return
            val totalFiles = JSONObject(String(manBytes)).optJSONArray("files")?.length() ?: 0
            sendJson(out, Protocol.MSG_MANIFEST_ACK, JSONObject().put("ok", true))

            val destRoot = resolveDestinationRoot()
            var verified = 0
            val jobStartNs = System.nanoTime()
            var totalBytesRecv = 0L

            while (true) {
                val (type, payload) = readFrame(inp)
                if (type == Protocol.MSG_JOB_COMPLETE) break
                if (type != Protocol.MSG_FILE_START) continue

                val meta = JSONObject(String(payload))
                val rawRel = meta.optString("relativePath", "received_file")
                val expectedSize = meta.optLong("size", -1L)
                val expectedSha = meta.optString("sha256", "")
                val targetFile = safeResolveTarget(destRoot, rawRel)
                if (targetFile == null || expectedSize < 0L || destRoot.usableSpace < expectedSize + 1024L * 1024L) {
                    sendJson(out, Protocol.MSG_FILE_ACK, JSONObject().put("ok", false).put("error", "Invalid path or insufficient storage"))
                    continue
                }

                targetFile.parentFile?.mkdirs()
                val tmp = File(targetFile.parentFile, ".${targetFile.name}.part")
                partFile = tmp
                sendJson(out, Protocol.MSG_FILE_ACK, JSONObject().put("offset", 0L))

                val md = MessageDigest.getInstance("SHA-256")
                var receivedBytes = 0L
                FileOutputStream(tmp).use { fos ->
                    val bos = BufferedOutputStream(fos, 256 * 1024)
                    while (true) {
                        val (ft, fp) = readFrame(inp)
                        if (ft == Protocol.MSG_FILE_CHUNK) {
                            if (fp.size < 8) throw IllegalStateException("Corrupt chunk header")
                            val dataLen = fp.size - 8
                            bos.write(fp, 8, dataLen)
                            md.update(fp, 8, dataLen)
                            receivedBytes += dataLen
                            totalBytesRecv += dataLen
                            val elapsedSec = maxOf(0.05, (System.nanoTime() - jobStartNs) / 1_000_000_000.0)
                            val mbps = (totalBytesRecv / (1024.0 * 1024.0)) / elapsedSec
                            onProgress(verified, totalFiles, targetFile.name, mbps)
                        } else if (ft == Protocol.MSG_FILE_END) {
                            break
                        } else {
                            throw IllegalStateException("Unexpected frame type $ft")
                        }
                    }
                    bos.flush()
                }

                val actualSha = md.digest().joinToString("") { "%02x".format(it) }
                val ok = (receivedBytes == expectedSize) && (expectedSha.isEmpty() || actualSha.equals(expectedSha, ignoreCase = true))
                if (ok) {
                    val finalDest = uniqueDestination(targetFile)
                    if (!tmp.renameTo(finalDest)) {
                        tmp.copyTo(finalDest, overwrite = true)
                        tmp.delete()
                    }
                    partFile = null
                    verified++
                    sendJson(out, Protocol.MSG_FILE_ACK, JSONObject().put("ok", true))
                    onProgress(verified, totalFiles, finalDest.name, 0.0)
                } else {
                    tmp.delete()
                    partFile = null
                    sendJson(out, Protocol.MSG_FILE_ACK, JSONObject().put("ok", false).put("error", "SHA-256 or size mismatch"))
                }
            }
            onStatus("Received $verified/$totalFiles verified file(s) in ${destRoot.absolutePath}")
        } catch (e: Exception) {
            partFile?.delete()
            onStatus("Receiver session ended: ${e.message}")
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private fun waitForPairingDecision(peerName: String, sasCode: String): Boolean {
        val lock = Object()
        var decided = false
        var accepted = false
        onSasPrompt(peerName, sasCode) { ok ->
            synchronized(lock) {
                accepted = ok
                decided = true
                lock.notifyAll()
            }
        }
        synchronized(lock) {
            val deadline = System.currentTimeMillis() + 60_000L
            while (!decided && System.currentTimeMillis() < deadline) {
                lock.wait(500L)
            }
        }
        return accepted
    }

    private fun resolveDestinationRoot(): File {
        val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val candidate = File(dl, "DirectDrop")
        if ((candidate.exists() || candidate.mkdirs()) && candidate.canWrite()) return candidate
        return File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "DirectDrop").apply { mkdirs() }
    }

    private fun safeResolveTarget(root: File, rawRel: String): File? {
        val clean = rawRel.replace('\\', '/').trimStart('/')
        if (clean.isEmpty() || clean.contains("..") || clean.contains('\u0000')) return null
        val target = File(root, clean).canonicalFile
        val rootCanon = root.canonicalFile
        if (!target.path.startsWith(rootCanon.path + File.separator)) return null
        return target
    }

    private fun uniqueDestination(f: File): File {
        if (!f.exists()) return f
        val base = f.nameWithoutExtension
        val ext = if (f.extension.isNotEmpty()) ".${f.extension}" else ""
        var i = 1
        while (true) {
            val cand = File(f.parentFile, "$base ($i)$ext")
            if (!cand.exists()) return cand
            i++
        }
    }

    private fun sendJson(out: DataOutputStream, type: Short, obj: JSONObject) {
        val payload = obj.toString().toByteArray(Charsets.UTF_8)
        val hdr = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(Protocol.MAGIC)
            putShort(Protocol.VERSION_MAJOR)
            putShort(Protocol.VERSION_MINOR)
            putShort(type)
            putShort(0)
            putInt(payload.size)
        }
        out.write(hdr.array())
        if (payload.isNotEmpty()) out.write(payload)
        out.flush()
    }

    private fun readFrame(inp: DataInputStream): Pair<Short, ByteArray> {
        val hdr = ByteArray(16)
        inp.readFully(hdr)
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
        if (bb.int != Protocol.MAGIC) throw IllegalStateException("Invalid protocol magic")
        bb.short; bb.short
        val type = bb.short
        bb.short
        val len = bb.int
        if (len < 0 || len > 4 * 1024 * 1024) throw IllegalStateException("Oversized frame: $len")
        val payload = ByteArray(len)
        if (len > 0) inp.readFully(payload)
        return type to payload
    }
}
