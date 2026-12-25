package dev.questmac.core

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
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
        val counter = AtomicLong()
        val seen = ArrayList<Long>()
        repeat(3) {
            val r = VideoReceiver(InetSocketAddress(mac.localAddress, mac.localPort), 0, keys, counter) {}
            repeat(5) { r.requestKeyframe() }
            repeat(5) { val p = DatagramPacket(ByteArray(2048), 2048); mac.receive(p); seen += ByteBuffer.wrap(p.data).long }
            r.stop()
        }
        mac.close()
        assertTrue(seen.size == 15)
        assertEquals(seen.size, seen.toSet().size)
    }
}
