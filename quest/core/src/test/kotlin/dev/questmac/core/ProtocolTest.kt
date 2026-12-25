package dev.questmac.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPrivateKeySpec
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

class MemorySecrets : SecretStore {
    val saved = HashMap<String, ByteArray>()
    override fun secret(macId: String) = saved[macId]
    override fun save(macId: String, name: String, secret: ByteArray) { saved[macId] = secret }
}

class ProtocolTest {
    private val v = JSONObject(File("../../protocol/vectors.json").readText())

    private fun keyPair(priv: String, pub: String): KeyPair {
        val spec = AlgorithmParameters.getInstance("EC").run { init(ECGenParameterSpec("secp256r1")); getParameterSpec(ECParameterSpec::class.java) }
        return KeyPair(Crypto.decode(hex(pub)), KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(BigInteger(1, hex(priv)), spec)))
    }

    private fun check(paired: Boolean) {
        val e = v.getJSONObject(if (paired) "paired" else "unpaired")
        val store = MemorySecrets().apply { if (paired) saved["mac-1"] = hex(v.getString("secret")) }
        val h = ClientHandshake(Identity(v.getString("idQ"), "Quest"), "mac-1", store, keyPair(v.getString("privQ"), v.getString("pubQ")), hex(v.getString("nonceQ")))
        assertEquals(v.getString("commit"), ClientHandshake.unb64(JSONObject(String(h.hello())).getString("commit")).hex())
        h.finish(JSONObject().put("v", 1).put("id", v.getString("idM")).put("name", "Mac").put("known", paired)
            .put("pub", ClientHandshake.b64(hex(v.getString("pubM")))).put("nonce", ClientHandshake.b64(hex(v.getString("nonceM")))).toString().toByteArray())
        val s = h.session
        assertEquals(paired, s.paired)
        assertEquals(e.getString("code"), s.code)
        for ((name, key) in mapOf("tcpQ2M" to s.tcpQ2M, "tcpM2Q" to s.tcpM2Q, "udpQ2M" to s.udpQ2M, "udpM2Q" to s.udpM2Q, "pair" to s.pairSecret))
            assertEquals(name, e.getString(name), key.hex())
        assertEquals(e.getString("sealed7"), SealKey(s.tcpQ2M).seal(7, "hello".toByteArray()).hex())
    }

    @Test fun matchesVectorsUnpaired() = check(false)
    @Test fun matchesVectorsPaired() = check(true)

    @Test fun rejectsPointOffTheCurve() {
        val bad = hex(v.getString("pubM")).also { it[64] = (it[64].toInt() xor 1).toByte() }
        assertThrows(IllegalArgumentException::class.java) { Crypto.decode(bad) }
    }

    @Test fun anotherMacCannotUseTheStoredSecret() {
        val store = MemorySecrets().apply { saved["mac-1"] = ByteArray(32) }
        val h = ClientHandshake(Identity("q", "q"), "mac-1", store)
        h.hello()
        h.finish(JSONObject().put("v", 1).put("id", "evil").put("known", true).put("pub", ClientHandshake.b64(hex(v.getString("pubM"))))
            .put("nonce", ClientHandshake.b64(ByteArray(32))).toString().toByteArray())
        assertFalse(h.session.paired)
    }

    @Test fun pipeRejectsTamperingAndReplay() {
        val key = ByteArray(32) { 1 }
        val out = ByteArrayOutputStream()
        FramePipe(DataInputStream(ByteArrayInputStream(ByteArray(0))), out).apply { secure(key, key); write("one".toByteArray()); write("two".toByteArray()) }
        val wire = out.toByteArray()
        fun reader(b: ByteArray) = FramePipe(DataInputStream(ByteArrayInputStream(b)), ByteArrayOutputStream()).apply { secure(key, key) }
        reader(wire).run { assertArrayEquals("one".toByteArray(), read()); assertArrayEquals("two".toByteArray(), read()) }
        val first = wire.copyOf(wire.size / 2)
        reader(first + first).run { read(); assertThrows(ProtocolException::class.java) { read() } }
        reader(wire.clone().also { it[6] = (it[6].toInt() xor 1).toByte() }).run { assertThrows(ProtocolException::class.java) { read() } }
    }

    @Test fun keyMapHasNoDuplicates() = assertTrue(MacKeys.all.size == MacKeys.all.toSet().size)
}
