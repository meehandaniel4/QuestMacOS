package dev.questmac.core

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaLinkTest {
    private fun keys() = SessionKeys("q", "m", ByteArray(65) { 4 }, ByteArray(65) { 5 }, ByteArray(32) { 1 }, ByteArray(32) { 2 }, ByteArray(32) { 3 }, null)

    /** Stands in for the Mac: seals with the Mac's keys and reads what the headset sends. */
    private inner class FakeMac {
        val keys = keys()
        val socket = DatagramSocket(0, InetAddress.getLoopbackAddress()).apply { soTimeout = 3000 }
        val address = InetSocketAddress(socket.localAddress, socket.localPort)
        private val opener = SealKey(keys.udpQ2M)
        private val sealer = SealKey(keys.udpM2Q)
        private var next = 0L
        private var quest: InetSocketAddress? = null

        /** The headset's first packet tells us its port. Returns its counter. */
        fun awaitQuest(): Long = receive().first

        /** Next packet from the headset: its counter and the opened plaintext. */
        fun receive(): Pair<Long, ByteArray> {
            val p = DatagramPacket(ByteArray(2048), 2048)
            socket.receive(p)
            quest = InetSocketAddress(p.address, p.port)
            val n = ByteBuffer.wrap(p.data, 0, 8).long
            return n to opener.open(n, p.data, 8, p.length - 8)
        }

        fun datagram(n: Long, plain: ByteArray, seal: SealKey = sealer): ByteArray {
            val body = seal.seal(n, plain)
            return ByteBuffer.allocate(8 + body.size).putLong(n).put(body).array()
        }

        /** Sends a valid packet with the next counter. */
        fun send(plain: ByteArray) = sendBytes(datagram(next++, plain))
        fun sendBytes(bytes: ByteArray) = socket.send(DatagramPacket(bytes, bytes.size, quest))
        fun frame(stream: Int, id: Int) = send(video(stream, id))
    }

    /** One keyframe made of one part. */
    private fun video(stream: Int, id: Int): ByteArray {
        val data = byteArrayOf(id.toByte(), 9)
        return ByteBuffer.allocate(Udp.VIDEO_HEADER + data.size).put(Udp.VIDEO.toByte()).put(stream.toByte()).putInt(id)
            .putShort(0).putShort(1).put(1).putLong(id * 100L).put(data).array()
    }

    private fun waitFor(what: String, test: () -> Boolean) {
        val end = System.nanoTime() + 3_000_000_000L
        while (!test()) { assertTrue("Timed out waiting for $what", System.nanoTime() < end); Thread.sleep(5) }
    }

    @Test fun streamsArriveInOrderPerStream() {
        val mac = FakeMac()
        val got = CopyOnWriteArrayList<Pair<Int, Int>>()
        val link = MediaLink(mac.address, mac.keys, { s, f -> got += s to f.id }, { _, _ -> })
        mac.awaitQuest()
        link.open(1, 1); link.open(2, 1)
        Thread.sleep(20)
        repeat(30) { i -> mac.frame(1, i + 1); mac.frame(2, i + 1) }
        waitFor("all frames") { got.size == 60 }
        assertEquals((1..30).toList(), got.filter { it.first == 1 }.map { it.second })
        assertEquals((1..30).toList(), got.filter { it.first == 2 }.map { it.second })
        link.stop(); mac.socket.close()
    }

    @Test fun reopenedStreamIgnoresFramesBeforeItsFirstFrame() {
        val mac = FakeMac()
        val got = CopyOnWriteArrayList<Pair<Int, Int>>()
        val link = MediaLink(mac.address, mac.keys, { s, f -> got += s to f.id }, { _, _ -> })
        mac.awaitQuest()
        link.open(1, 1)
        Thread.sleep(20)
        repeat(5) { mac.frame(1, it + 1) }
        waitFor("five frames") { got.size == 5 }
        link.open(1, 50)
        Thread.sleep(20)
        mac.frame(1, 49); mac.frame(1, 50); mac.frame(1, 51)
        waitFor("frames from 50") { got.size == 7 }
        Thread.sleep(50)
        assertEquals(listOf(1, 2, 3, 4, 5, 50, 51), got.map { it.second })
        link.stop(); mac.socket.close()
    }

    /** Every datagram carries a counter nobody else used, across stream restarts and closes. */
    @Test fun everyDatagramUsesANewCounter() {
        val mac = FakeMac()
        val link = MediaLink(mac.address, mac.keys, { _, _ -> }, { _, _ -> })
        val seen = arrayListOf(mac.awaitQuest())
        repeat(100) { i ->
            val s = 1 + i % 2
            link.open(s, 1); link.send(Udp.keyframe(s)); link.close(s)
        }
        while (seen.size < 200) seen += mac.receive().first
        link.stop(); mac.socket.close()
        assertEquals(seen.size, seen.toSet().size)
    }

    @Test fun tamperedForgedAndReplayedPacketsAreIgnored() {
        val mac = FakeMac()
        val got = CopyOnWriteArrayList<Int>()
        val link = MediaLink(mac.address, mac.keys, { _, f -> got += f.id }, { _, _ -> })
        mac.awaitQuest()
        link.open(1, 1)
        Thread.sleep(20)
        val first = mac.datagram(0, video(1, 1))
        mac.sendBytes(first)
        waitFor("frame 1") { got.size == 1 }
        // A copy of a good packet is no new frame.
        mac.sendBytes(first)
        // Sealed once, then sent once as a changed copy and once as the genuine packet: a counter is never sealed twice.
        val genuine = mac.datagram(1, video(1, 2))
        // A changed byte breaks the tag, and a packet sealed with another key is not from our Mac.
        mac.sendBytes(genuine.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() })
        mac.sendBytes(mac.datagram(2, video(1, 3), SealKey(ByteArray(32) { 9 })))
        Thread.sleep(50)
        assertEquals(listOf(1), got.toList())
        // Neither of those used up counter 1, so the genuine frame 2 with it is still accepted.
        mac.sendBytes(genuine)
        waitFor("frame 2") { got.size == 2 }
        assertEquals(listOf(1, 2), got.toList())
        link.stop(); mac.socket.close()
    }

    @Test fun typesFromSixUpGoToTheOtherCallback() {
        val mac = FakeMac()
        val got = CopyOnWriteArrayList<Pair<Int, Int>>()
        val link = MediaLink(mac.address, mac.keys, { _, _ -> }, { t, b -> got += t to b.get().toInt() })
        mac.awaitQuest()
        mac.send(byteArrayOf(6, 42))
        waitFor("the audio message") { got.size == 1 }
        assertEquals(listOf(6 to 42), got.toList())
        link.stop(); mac.socket.close()
    }
}
