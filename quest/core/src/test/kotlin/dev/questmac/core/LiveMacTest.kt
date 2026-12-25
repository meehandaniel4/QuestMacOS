package dev.questmac.core

import java.io.File
import java.net.InetSocketAddress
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
        @Volatile var stream: StreamInfo? = null
        @Volatile var closed: String? = null
        val notices = CopyOnWriteArrayList<String>()
        val frames = CopyOnWriteArrayList<Frame>()
        val delays = CopyOnWriteArrayList<Double>()
        lateinit var client: MacClient
        override fun onPairing(mac: Identity, code: String) { this.code = code; client.confirmPairing() }
        override fun onConnected(mac: Identity) { connected = true; println("connected to ${mac.id.take(8)}") }
        override fun onStream(info: StreamInfo) { stream = info; println(info) }
        override fun onStreamStop(stream: Int) {}
        override fun onFrame(stream: Int, frame: Frame) { frames += frame; if (!frame.repeat) delays += (client.macTimeUs() - frame.shownUs) / 1000.0 }
        override fun onNotice(text: String) { notices += text; println("notice: $text") }
        override fun onClosed(reason: String) { closed = reason; println("closed: $reason") }
    }

    private fun waitFor(ms: Long, what: String, test: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!test()) { assertTrue("Timed out waiting for $what", System.nanoTime() < end); Thread.sleep(10) }
    }

    private fun open(store: MemorySecrets, mac: String?): Log = Log().also {
        it.client = MacClient(InetSocketAddress("localhost", 47820), Identity("live-test", "Live test"), mac, store, it)
        it.client.start()
    }

    @Test fun pairsStreamsAndReconnects() {
        assumeTrue(System.getenv("QUESTMAC_LIVE") != null)
        val store = MemorySecrets()
        val first = open(store, null)
        waitFor(5000, "pairing") { first.connected }
        assertNotNull("first connection must pair", first.code)
        waitFor(30_000, "the stream: ${first.notices}") { first.stream != null }
        waitFor(5000, "a first frame") { first.frames.isNotEmpty() }
        // Moving the cursor makes the screen change.
        repeat(300) { i -> first.client.send(Msg.pointer(0, 0, 0, 0.2f + i * 0.002f, 0.5f)); Thread.sleep(16) }
        Thread.sleep(500)
        val f = first.frames.toList()
        assertTrue(f.first().key)
        f.zipWithNext { a, b -> assertTrue(b.id == a.id + 1 || b.key) }
        assertTrue("shown time must be sane", first.delays.all { it > -100 && it < 2000 })
        val d = first.delays.sorted()
        println("frames ${f.size}, keyframes ${f.count { it.key }}, bytes ${f.sumOf { it.data.size }}, shown-to-received ms p50 %.1f p95 %.1f, round trip %.2f ms, resends ${first.client.resends}".format(Stat.p(d, .5), Stat.p(d, .95), first.client.roundTripMs))
        File("build/live.h265").apply { parentFile.mkdirs() }.outputStream().use { o -> f.forEach { o.write(it.data) } }

        // Drop the connection without a goodbye, then come back.
        first.client.close()
        waitFor(2000, "close") { first.closed != null }
        val t = System.nanoTime()
        val second = open(store, store.saved.keys.single())
        waitFor(10_000, "video after reconnecting") { second.frames.isNotEmpty() }
        println("reconnected with video in ${(System.nanoTime() - t) / 1_000_000} ms")
        assertEquals("a known headset must not pair again", null, second.code)
        second.client.close()

        // Someone who knows the names but not the secret gets nowhere.
        val thief = MemorySecrets().apply { saved[store.saved.keys.single()] = ByteArray(32) }
        val third = open(thief, thief.saved.keys.single())
        waitFor(5000, "rejection") { third.closed != null }
        assertTrue(!third.closed!!.isEmpty() && third.stream == null)
    }

    private object Stat { fun p(s: List<Double>, q: Double) = if (s.isEmpty()) Double.NaN else s[minOf(s.size - 1, (s.size * q).toInt())] }
}
