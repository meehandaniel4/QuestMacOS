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
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        h.finish(JSONObject().put("v", 2).put("id", v.getString("idM")).put("name", "Mac").put("known", paired)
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
        h.finish(JSONObject().put("v", 2).put("id", "evil").put("known", true).put("pub", ClientHandshake.b64(hex(v.getString("pubM"))))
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

    private fun body(m: ByteArray) = JSONObject(String(m, 1, m.size - 1, Charsets.UTF_8))

    @Test fun viewListsTheLevelOfEachMonitor() = assertArrayEquals(byteArrayOf(52, 2, 1, 3, 2, 1), Msg.view(mapOf(1 to 3, 2 to 1)))

    @Test fun monitorsMessageCarriesTheWantedState() {
        val layout = Layout("t", "Test", Arc.standard())
        val spots = Arrange.desktops(layout.monitors, layout.home, 1)
        val m = Msg.monitors(7, layout, 1, spots, false)
        assertEquals(Msg.MONITORS, m[0].toInt())
        val j = body(m)
        assertEquals(7, j.getInt("rev"))
        assertEquals(1, j.getInt("primary"))
        assertFalse(j.getBoolean("main"))
        val list = j.getJSONArray("monitors")
        assertEquals(listOf(1, 2, 3), (0 until list.length()).map { list.getJSONObject(it).getInt("id") })
        val center = list.getJSONObject(0)
        assertEquals("Center", center.getString("name"))
        assertEquals(1920, center.getInt("w"))
        assertEquals(1080, center.getInt("h"))
        assertEquals(0, center.getInt("x"))
        assertEquals(0, center.getInt("y"))
        assertFalse(center.getBoolean("hidden"))
        assertEquals(2560, list.getJSONObject(1).getInt("w"))
        // Main Screen is listed only when it is on, with id 0 after the monitors.
        val withMain = body(Msg.monitors(8, layout, 1, spots, true)).getJSONArray("monitors")
        assertEquals(0, withMain.getJSONObject(3).getInt("id"))
    }

    @Test fun macMonitorsParsesFullMinimalAndJunkJson() {
        val full = JSONObject("""{"rev":7,"max":6,"why":"","monitors":[{"id":1,"state":"adjusted","w":1920,"h":1080,"text":"Smaller"}],"main":{"available":true,"on":false,"w":1470,"h":956,"text":""}}""")
        MacMonitors.parse(full).let {
            assertEquals(7, it.rev)
            assertEquals(6, it.max)
            assertEquals(MonitorState(1, "adjusted", Points(1920, 1080), "Smaller"), it.monitors.single())
            assertTrue(it.mainAvailable)
            assertFalse(it.mainOn)
            assertEquals(Points(1472, 960), it.mainPoints)
        }
        MacMonitors.parse(JSONObject("""{"rev":1,"monitors":[]}""")).let {
            assertEquals(0, it.max)
            assertEquals("", it.why)
            assertTrue(it.monitors.isEmpty())
            assertFalse(it.mainAvailable)
            assertNull(it.mainPoints)
        }
        // A report without a revision, or a monitor without an id, is damaged.
        assertThrows(JSONException::class.java) { MacMonitors.parse(JSONObject("""{"rev":"x","monitors":[]}""")) }
        assertThrows(JSONException::class.java) { MacMonitors.parse(JSONObject("""{"rev":1,"monitors":[{"w":1,"h":1}]}""")) }
        assertThrows(IllegalArgumentException::class.java) { MacMonitors.parse(JSONObject("""{"rev":1,"monitors":[{"id":1,"w":0,"h":0}]}""")) }
    }

    @Test fun macStatusParsesFullMinimalAndJunkJson() {
        MacStatus.parse(JSONObject("""{"battery":0.82,"charging":true,"power":true,"lidClosed":false,"thermal":2,"canSee":true,"canControl":false,"locked":true}""")).let {
            assertEquals(0.82f, it.battery!!, 1e-6f)
            assertTrue(it.charging && it.power && it.canSee && it.locked)
            assertFalse(it.lidClosed || it.canControl)
            assertEquals(2, it.thermal)
        }
        MacStatus.parse(JSONObject("{}")).let {
            assertNull(it.battery)
            assertFalse(it.charging || it.canSee || it.locked)
            assertEquals(0, it.thermal)
        }
        // Junk values fall back to defaults or are clamped; nothing throws.
        MacStatus.parse(JSONObject("""{"battery":"lots","thermal":9}""")).let {
            assertNull(it.battery)
            assertEquals(3, it.thermal)
        }
        MacStatus.parse(JSONObject("""{"battery":7}""")).let { assertEquals(1f, it.battery!!, 1e-6f) }
    }
}
