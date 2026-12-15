package com.directdrop.app

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Authenticated, encrypted session for non-socket transports (USB-C AOA).
 * Uses ephemeral ECDH (P-256) + HKDF-SHA256 + AES-256-GCM with monotonic sequence
 * numbers and a 6-digit SAS verification code derived from both public keys & nonces.
 */
class UsbCryptoSession(
    rawIn: InputStream,
    rawOut: OutputStream
) {
    private val inp = DataInputStream(rawIn)
    private val out = DataOutputStream(rawOut)
    private var aesKey: SecretKeySpec? = null
    private var sendSeq: Long = 0L
    private var recvSeq: Long = 0L

    fun performHandshake(isInitiator: Boolean): String {
        val kpg = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        }
        val kp = kpg.generateKeyPair()
        val myPub = kp.public.encoded
        val myNonce = ByteArray(16).also { SecureRandom().nextBytes(it) }

        val peerPub: ByteArray
        val peerNonce: ByteArray
        if (isInitiator) {
            writeRawPacket(myPub, myNonce)
            val (pPub, pNonce) = readRawPacket()
            peerPub = pPub
            peerNonce = pNonce
        } else {
            val (pPub, pNonce) = readRawPacket()
            peerPub = pPub
            peerNonce = pNonce
            writeRawPacket(myPub, myNonce)
        }

        val kf = KeyFactory.getInstance("EC")
        val remotePub = kf.generatePublic(X509EncodedKeySpec(peerPub))
        val ka = KeyAgreement.getInstance("ECDH").apply {
            init(kp.private)
            doPhase(remotePub, true)
        }
        val sharedSecret = ka.generateSecret()

        // Order transcript deterministically so both endpoints derive identical keys & SAS
        val (firstPub, secondPub, firstNonce, secondNonce) = if (isInitiator) {
            listOf(myPub, peerPub, myNonce, peerNonce)
        } else {
            listOf(peerPub, myPub, peerNonce, myNonce)
        }

        val salt = MessageDigest.getInstance("SHA-256").run {
            update(firstNonce)
            update(secondNonce)
            digest()
        }
        val okm = hkdfSha256(sharedSecret, salt, "DirectDrop-USB-AES256GCM".toByteArray(), 32)
        aesKey = SecretKeySpec(okm, "AES")

        val sasDigest = MessageDigest.getInstance("SHA-256").run {
            update(firstPub)
            update(secondPub)
            update(firstNonce)
            update(secondNonce)
            digest()
        }
        val codeInt = ByteBuffer.wrap(sasDigest, 0, 4).order(ByteOrder.BIG_ENDIAN).int and 0x7FFFFFFF
        return "%06d".format(codeInt % 1_000_000)
    }

    fun sendEncryptedFrame(type: Short, payload: ByteArray) {
        val key = aesKey ?: throw IllegalStateException("USB session not authenticated")
        val frame = ByteBuffer.allocate(16 + payload.size).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(Protocol.MAGIC)
            putShort(Protocol.VERSION_MAJOR)
            putShort(Protocol.VERSION_MINOR)
            putShort(type)
            putShort(0)
            putInt(payload.size)
            if (payload.isNotEmpty()) put(payload)
        }.array()

        val seq = sendSeq++
        val iv = ByteArray(12)
        ByteBuffer.wrap(iv).order(ByteOrder.BIG_ENDIAN).putLong(4, seq)
        val aad = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(seq).array()

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        val ct = cipher.doFinal(frame)

        synchronized(out) {
            out.writeLong(seq)
            out.writeInt(ct.size)
            out.write(ct)
            out.flush()
        }
    }

    fun readEncryptedFrame(): Pair<Short, ByteArray> {
        val key = aesKey ?: throw IllegalStateException("USB session not authenticated")
        val seq = inp.readLong()
        if (seq != recvSeq) throw SecurityException("USB replay/out-of-order frame ($seq != $recvSeq)")
        recvSeq++
        val ctLen = inp.readInt()
        if (ctLen <= 16 || ctLen > 2 * 1024 * 1024) throw SecurityException("Invalid encrypted USB frame size: $ctLen")
        val ct = ByteArray(ctLen)
        inp.readFully(ct)

        val iv = ByteArray(12)
        ByteBuffer.wrap(iv).order(ByteOrder.BIG_ENDIAN).putLong(4, seq)
        val aad = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(seq).array()

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        val plain = cipher.doFinal(ct)

        val bb = ByteBuffer.wrap(plain).order(ByteOrder.BIG_ENDIAN)
        if (bb.int != Protocol.MAGIC) throw SecurityException("Invalid USB frame magic")
        bb.short; bb.short
        val type = bb.short
        bb.short
        val len = bb.int
        if (len < 0 || len > plain.size - 16) throw SecurityException("Corrupt USB frame length")
        val payload = ByteArray(len)
        if (len > 0) bb.get(payload)
        return type to payload
    }

    private fun writeRawPacket(pub: ByteArray, nonce: ByteArray) {
        synchronized(out) {
            out.writeInt(pub.size)
            out.write(pub)
            out.writeInt(nonce.size)
            out.write(nonce)
            out.flush()
        }
    }

    private fun readRawPacket(): Pair<ByteArray, ByteArray> {
        val pubLen = inp.readInt()
        if (pubLen <= 0 || pubLen > 512) throw EOFException("Invalid public key length: $pubLen")
        val pub = ByteArray(pubLen)
        inp.readFully(pub)
        val nonceLen = inp.readInt()
        if (nonceLen != 16) throw EOFException("Invalid nonce length: $nonceLen")
        val nonce = ByteArray(nonceLen)
        inp.readFully(nonce)
        return pub to nonce
    }

    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info)
        mac.update(1.toByte())
        return mac.doFinal().copyOf(len)
    }
}
