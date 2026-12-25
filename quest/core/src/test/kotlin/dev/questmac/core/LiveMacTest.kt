package dev.questmac.core

import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Talks to a debug build of the Mac app started with QUESTMAC_TEST_AUTOPAIR=1. See mac/scripts/live-test.sh. */
class LiveMacTest {
    private class Log : MacClient.Events {
        @Volatile var code: String? = null
        @Volatile var connected = false
        @Volatile var state: MacMonitors? = null
        @Volatile var closed: String? = null
        @Volatile var bye: String? = null
        val streams = ConcurrentHashMap<Int, StreamInfo>()
        val stopped = CopyOnWriteArrayList<Int>()
        val notices = CopyOnWriteArrayList<String>()
        val frames = ConcurrentHashMap<Int, CopyOnWriteArrayList<Frame>>()
        val delays = ConcurrentHashMap<Int, CopyOnWriteArrayList<Double>>()
        lateinit var client: MacClient
        override fun onPairing(mac: Identity, code: String) { this.code = code; client.confirmPairing() }
        override fun onConnected(mac: Identity) { connected = true; println("connected to ${mac.id.take(8)}") }
        override fun onStream(info: StreamInfo) { streams[info.stream] = info; println(info) }
        override fun onStreamStop(stream: Int) { stopped += stream; streams -= stream; println("notice: stream $stream stopped") }
        override fun onFrame(stream: Int, frame: Frame) {
            frames.getOrPut(stream) { CopyOnWriteArrayList() } += frame
            if (!frame.repeat) delays.getOrPut(stream) { CopyOnWriteArrayList() } += (client.macTimeUs() - frame.shownUs) / 1000.0
        }
        override fun onNotice(text: String) { notices += text; println("notice: $text") }
        override fun onMonitors(state: MacMonitors) { this.state = state; println("notice: $state") }
        override fun onStatus(status: MacStatus) { println("notice: $status") }
        override fun onClosed(reason: String, bye: String?) { this.bye = bye; closed = reason; println("closed: $reason") }
        fun count(id: Int) = frames[id]?.size ?: 0
    }

    private fun waitFor(ms: Long, what: String, test: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!test()) { assertTrue("Timed out waiting for $what", System.nanoTime() < end); Thread.sleep(10) }
    }

    private fun open(store: MemorySecrets, mac: String?, cable: InetSocketAddress? = null): Log = Log().also {
        it.client = MacClient(InetSocketAddress("localhost", 47820), Identity("live-test", "Live test"), mac, store, it, cable)
        it.client.start()
    }

    private val model = MonitorsModel(Layout("current", "Current", Arc.standard()))
    private var clock = 0L
    /** Sends the wanted monitors like the headset does. */
    private fun want(to: Log) { clock += 1000; to.client.send(model.poll(clock)!!) }

    @Test fun threeMonitorsResizeAndReconnect() {
        assumeTrue(System.getenv("QUESTMAC_LIVE") != null)
        val store = MemorySecrets()
        val first = open(store, null)
        waitFor(5000, "pairing") { first.connected }
        assertNotNull("first connection must pair", first.code)
        model.connected(clock); want(first)
        waitFor(60_000, "three streams: ${first.notices}") { first.streams.keys == setOf(1, 2, 3) }
        waitFor(10_000, "a picture on each") { (1..3).all { first.count(it) > 0 } }
        // Moving the cursor over all three makes every screen change.
        for (id in 1..3) repeat(120) { i -> first.client.send(Msg.pointer(id, 0, 0, 0.2f + i * 0.005f, 0.5f)); Thread.sleep(16) }
        Thread.sleep(500)
        for (id in 1..3) {
            val f = first.frames[id]!!.toList()
            assertTrue(f.first().key)
            f.zipWithNext { a, b -> assertTrue(b.id == a.id + 1 || b.key) }
            assertTrue("shown time must be sane", first.delays[id]!!.all { it > -100 && it < 5000 })
            val d = first.delays[id]!!.sorted()
            println("monitor $id: frames ${f.size}, keyframes ${f.count { it.key }}, bytes ${f.sumOf { it.data.size }}, shown-to-received ms p50 %.1f p95 %.1f, round trip %.2f ms, resends ${first.client.resends}".format(Stat.p(d, .5), Stat.p(d, .95), first.client.roundTripMs))
            File("build/live$id.h265").apply { parentFile.mkdirs() }.outputStream().use { o -> f.forEach { o.write(it.data) } }
        }

        // A new size, then one monitor fewer.
        val old = first.streams.getValue(3)
        model.put(model.spec(3)!!.copy(points = Points(1600, 1000)), clock); want(first)
        var t = System.nanoTime()
        waitFor(30_000, "the new size") { first.streams[3].let { it != null && it != old && Math.abs(it.width.toFloat() / it.height - 1.6f) < 0.02f } }
        val from = first.streams.getValue(3).firstFrame
        waitFor(10_000, "a picture in the new size") { first.frames[3]!!.any { it.id >= from } }
        println("resized with video in ${(System.nanoTime() - t) / 1_000_000} ms, frames from $from")
        model.remove(2, clock); want(first)
        waitFor(20_000, "the stream to stop") { 2 in first.stopped }
        assertTrue("the others keep going", first.streams.keys.containsAll(setOf(1, 3)))

        // The headset's log must arrive too.
        first.client.send(Msg.log(true, "live test log line\n".toByteArray()))
        Thread.sleep(500) // a dropout throws away whatever wasn't sent yet

        // Drop the connection without a goodbye, then come back.
        first.client.close(bye = null)
        waitFor(2000, "close") { first.closed != null }
        t = System.nanoTime()
        // This time the way it goes over a USB cable: everything through TCP.
        val second = open(store, store.saved.keys.single(), InetSocketAddress("localhost", 47820))
        waitFor(10_000, "connection") { second.connected }
        model.connected(clock); want(second)
        waitFor(10_000, "video after reconnecting") { second.count(1) > 0 && second.count(3) > 0 }
        println("reconnected with video in ${(System.nanoTime() - t) / 1_000_000} ms")
        assertEquals("a known headset must not pair again", null, second.code)
        assertEquals("the size survived", 1.6f, second.streams.getValue(3).let { it.width.toFloat() / it.height }, 0.02f)
        assertTrue(second.client.onCable)
        val before = second.count(1)
        repeat(120) { i -> second.client.send(Msg.pointer(1, 0, 0, 0.2f + i * 0.005f, 0.5f)); Thread.sleep(16) }
        val u = second.delays[1]!!.sorted()
        println("monitor 1 over the cable path: ${second.count(1) - before} frames, ms p50 %.1f p95 %.1f, lost ${second.client.lostFrames}, resends ${second.client.resends}".format(Stat.p(u, .5), Stat.p(u, .95)))
        assertTrue("video must flow over the cable path", second.count(1) - before > 20)
        assertEquals(0, second.client.resends)
        // Vanish. live-test.sh checks that the Mac takes its monitors away.
        second.client.close(bye = null)

        // Someone who knows the names but not the secret gets nowhere.
        val thief = MemorySecrets().apply { saved[store.saved.keys.single()] = ByteArray(32) }
        val third = open(thief, thief.saved.keys.single())
        waitFor(5000, "rejection") { third.closed != null }
        assertTrue(!third.closed!!.isEmpty() && !third.connected || third.streams.isEmpty())
        Thread.sleep(12_000)
    }

    private object Stat { fun p(s: List<Double>, q: Double) = if (s.isEmpty()) Double.NaN else s[minOf(s.size - 1, (s.size * q).toInt())] }
}
