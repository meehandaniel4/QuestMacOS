package dev.questmac.core

import java.nio.ByteBuffer
import java.security.KeyPair
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.util.Base64
import org.json.JSONObject

class ProtocolException(message: String) : Exception(message)

/** Keys and pairing code for one connection. See protocol/PROTOCOL.md. */
class SessionKeys(
    idQ: String, idM: String, pubQ: ByteArray, pubM: ByteArray, nonceQ: ByteArray, nonceM: ByteArray,
    shared: ByteArray, secret: ByteArray?,
) {
    val paired = secret != null
    private val salt = Crypto.sha256(
        "questmac-v1".toByteArray(), lp(idQ), lp(idM), pubQ, pubM, nonceQ, nonceM, byteArrayOf(if (paired) 1 else 0),
    )
    private val ikm = if (secret != null) shared + secret else shared
    private fun key(info: String) = Crypto.hkdf32(ikm, salt, "questmac $info")

    val tcpQ2M = key("tcp q2m")
    val tcpM2Q = key("tcp m2q")
    val udpQ2M = key("udp q2m")
    val udpM2Q = key("udp m2q")
    val pairSecret = key("pair")
    val code: String = run {
        val n = ByteBuffer.wrap(Crypto.sha256("questmac-sas".toByteArray(), salt)).int.toLong() and 0xFFFFFFFFL
        (n % 1_000_000).toString().padStart(6, '0')
    }

    companion object {
        private fun lp(s: String) = s.toByteArray().let { byteArrayOf((it.size shr 8).toByte(), it.size.toByte()) + it }
        fun commit(pubQ: ByteArray, nonceQ: ByteArray) = Crypto.sha256("questmac-commit".toByteArray(), pubQ, nonceQ)
    }
}

data class Identity(val id: String, val name: String)

interface SecretStore {
    fun secret(macId: String): ByteArray?
    fun save(macId: String, name: String, secret: ByteArray)
}

/** The headset's side: hello(), then finish() with the Mac's reply. */
class ClientHandshake(
    private val me: Identity, private val expectedMac: String?, private val secrets: SecretStore,
    private val keys: KeyPair = Crypto.newKeyPair(),
    private val nonce: ByteArray = ByteArray(32).also(SecureRandom()::nextBytes),
) {
    private val pub = Crypto.encode(keys.public as ECPublicKey)
    lateinit var mac: Identity private set
    lateinit var session: SessionKeys private set

    fun hello(): ByteArray = JSONObject()
        .put("v", VERSION).put("id", me.id).put("name", me.name)
        .put("known", expectedMac != null && secrets.secret(expectedMac) != null)
        .put("commit", b64(SessionKeys.commit(pub, nonce))).toString().toByteArray()

    fun finish(reply: ByteArray): ByteArray {
        val j = JSONObject(String(reply))
        if (j.optInt("v") != VERSION) throw ProtocolException(Problem.VERSION.says("The Mac app is a different version. Update both apps."))
        mac = Identity(j.getString("id"), j.optString("name", "Mac").take(64))
        val macPub = unb64(j.getString("pub"))
        val macNonce = unb64(j.getString("nonce"))
        if (macNonce.size != 32) throw ProtocolException("Bad reply from the Mac")
        // Only a Mac we named in hello can use the stored secret.
        val secret = if (j.optBoolean("known") && mac.id == expectedMac) secrets.secret(mac.id) else null
        session = SessionKeys(me.id, mac.id, pub, macPub, nonce, macNonce, Crypto.agree(keys, Crypto.decode(macPub)), secret)
        return JSONObject().put("pub", b64(pub)).put("nonce", b64(nonce)).toString().toByteArray()
    }

    companion object {
        /** Version 2 added the shared UDP link and monitor messages. */
        const val VERSION = 2
        fun b64(b: ByteArray): String = Base64.getEncoder().encodeToString(b)
        fun unb64(s: String): ByteArray = Base64.getDecoder().decode(s)
        fun verifyCommit(commit: ByteArray, pub: ByteArray, nonce: ByteArray) = MessageDigest.isEqual(commit, SessionKeys.commit(pub, nonce))
    }
}
