package dev.questmac.core

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CounterTest {
    /** Reusing a counter with the same key would break the encryption. */
    @Test fun restartedStreamNeverRepeatsACounter() {
        val mac = DatagramSocket(0, InetAddress.getLoopbackAddress()).apply { soTimeout = 2000 }
        val b = ByteArray(32) { 7 }
        val a = Crypto.newKeyPair()
        val pub = Crypto.encode(a.public as java.security.interfaces.ECPublicKey)
        val keys = SessionKeys("q", "m", pub, pub, b, b, b, null)
        val link = MediaLink(InetSocketAddress(mac.localAddress, mac.localPort), keys, { _, _ -> }, { _, _ -> })
        val seen = ArrayList<Long>()
        // Three restarts of the same stream, then a second stream, all on one link.
        repeat(3) { round ->
            link.open(0, 1)
            repeat(5) { link.send(Udp.keyframe(0)) }
            link.close(0)
            link.open(1, 1 + round)
            link.close(1)
        }
        // Hellos and keyframe requests also use the counter, so read until enough arrived.
        while (seen.size < 15) { val p = DatagramPacket(ByteArray(2048), 2048); mac.receive(p); seen += ByteBuffer.wrap(p.data).long }
        link.stop()
        mac.close()
        assertTrue(seen.size >= 15)
        assertEquals(seen.size, seen.toSet().size)
    }
}
