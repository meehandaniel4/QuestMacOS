package dev.questmac.core

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object Crypto {
    fun sha256(vararg parts: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").run { parts.forEach(::update); digest() }

    private fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); parts.forEach(::update); doFinal() }

    /** One 32-byte block is all this protocol needs. */
    fun hkdf32(ikm: ByteArray, salt: ByteArray, info: String): ByteArray = hmac(hmac(salt, ikm), info.toByteArray(), byteArrayOf(1))

    fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").run { initialize(ECGenParameterSpec("secp256r1")); generateKeyPair() }

    fun encode(key: ECPublicKey): ByteArray {
        fun fixed(n: BigInteger): ByteArray = n.toByteArray().let { if (it.size >= 32) it.copyOfRange(it.size - 32, it.size) else ByteArray(32 - it.size) + it }
        return byteArrayOf(4) + fixed(key.w.affineX) + fixed(key.w.affineY)
    }

    fun decode(raw: ByteArray): ECPublicKey {
        require(raw.size == 65 && raw[0].toInt() == 4) { "Bad public key" }
        val x = BigInteger(1, raw.copyOfRange(1, 33))
        val y = BigInteger(1, raw.copyOfRange(33, 65))
        val spec = AlgorithmParameters.getInstance("EC").run { init(ECGenParameterSpec("secp256r1")); getParameterSpec(ECParameterSpec::class.java) }
        val p = (spec.curve.field as ECFieldFp).p
        // A point off the curve could leak our key, so check instead of trusting the provider.
        require(x < p && y < p && (y * y - (x * x * x + spec.curve.a * x + spec.curve.b)).mod(p).signum() == 0) { "Bad public key" }
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), spec)) as ECPublicKey
    }

    fun agree(own: KeyPair, peer: ECPublicKey): ByteArray =
        KeyAgreement.getInstance("ECDH").run { init(own.private); doPhase(peer, true); generateSecret() }
}

/** AES-256-GCM with a counter nonce. The caller must never reuse a counter for sealing. */
class SealKey(key: ByteArray) {
    private val spec = SecretKeySpec(key, "AES")
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")

    private fun nonce(counter: Long) = GCMParameterSpec(128, ByteBuffer.allocate(12).putInt(0).putLong(counter).array())

    @Synchronized fun seal(counter: Long, plain: ByteArray): ByteArray {
        cipher.init(Cipher.ENCRYPT_MODE, spec, nonce(counter))
        return cipher.doFinal(plain)
    }

    /** Throws if the data was changed or sealed with another key. */
    @Synchronized fun open(counter: Long, data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ByteArray {
        cipher.init(Cipher.DECRYPT_MODE, spec, nonce(counter))
        return cipher.doFinal(data, offset, length)
    }
}
