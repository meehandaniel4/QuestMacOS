package dev.questmac.core

import java.nio.ByteBuffer
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameAssemblerTest {
    private fun data(id: Int, packets: Int) = Random(id).nextBytes(packets * 1000 - 7)
    private fun split(id: Int, data: ByteArray, key: Boolean): List<ByteArray> {
        val chunks = data.toList().chunked(1000).map { it.toByteArray() }
        return chunks.mapIndexed { i, c ->
            ByteBuffer.allocate(Udp.VIDEO_HEADER + c.size).put(1).put(0).putInt(id).putShort(i.toShort()).putShort(chunks.size.toShort())
                .put(if (key) 1 else 0).putLong(id * 100L).put(c).array()
        }
    }

    /** A Mac and a lossy network in virtual time. Keyframes come only when asked for. */
    private inner class Sim(val loss: Double, val canResend: Boolean = true, seed: Int = 5) {
        val rnd = Random(seed)
        val out = ArrayList<Frame>()
        val sent = HashMap<Int, List<ByteArray>>()
        val wire = ArrayList<Pair<Long, () -> Unit>>()
        var now = 0L
        var id = 0
        var wantKey = true
        var keys = 0
        val a = FrameAssembler(0, send = { m -> wire += now + 3 to { onMac(m) } }, emit = { out += it })

        fun toQuest(p: ByteArray, extra: Long = 0) { if (rnd.nextDouble() >= loss) wire += now + 3 + extra to { a.packet(p, now) } }
        fun onMac(m: ByteArray) {
            if (rnd.nextDouble() < loss) return
            if (m[0].toInt() == Udp.KEYFRAME) wantKey = true
            if (m[0].toInt() == Udp.RESEND && canResend) {
                val b = ByteBuffer.wrap(m, 2, m.size - 2)
                val all = sent[b.int] ?: return
                if (!b.hasRemaining()) all.forEach { toQuest(it) }
                while (b.hasRemaining()) all.getOrNull(b.short.toInt())?.let { toQuest(it) }
            }
        }
        fun run(ms: Int, produce: Boolean = true) = repeat(ms) {
            now++
            if (produce && now % 16 == 0L) {
                id++
                val key = wantKey.also { wantKey = false }
                if (key) keys++
                val n = if (key) 60 else 8
                sent[id] = split(id, data(id, n), key)
                sent[id]!!.forEachIndexed { i, p -> toQuest(p, i / 20L) }
            }
            if (now % 20 == 0L && id > 0) toQuest(byteArrayOf(2, 0) + ByteBuffer.allocate(4).putInt(id).array())
            val due = wire.filter { it.first <= now }
            wire.removeAll(due)
            due.forEach { it.second() }
            a.poll(now)
        }
    }

    private fun checkOrder(out: List<Frame>) {
        assertTrue(out.first().key)
        out.zipWithNext { a, b -> assertTrue("gap ${a.id}->${b.id} without keyframe", b.id == a.id + 1 || (b.key && b.id > a.id)) }
        out.forEach { assertArrayEquals(data(it.id, if (it.key) 60 else 8), it.data); assertEquals(it.id * 100L, it.shownUs) }
    }

    @Test fun cleanNetworkNeedsNoRepairs() = Sim(0.0).run { run(3000); checkOrder(out); assertEquals(id - 1, out.size.coerceAtMost(id - 1)); assertEquals(0, a.resends); assertEquals(1, keys) }

    @Test fun threePercentLossIsRepairedWithoutLosingFrames() = Sim(0.03).run {
        run(10_000); run(100, produce = false)
        checkOrder(out)
        assertEquals(id, out.last().id)
        assertTrue("lost ${a.lostFrames} of $id", a.lostFrames <= id / 100)
    }

    @Test fun recoversWithKeyframesWhenResendsFail() = Sim(0.004, canResend = false).run {
        run(20_000); checkOrder(out)
        assertTrue("shown ${out.size} of $id", out.size > id / 2)
    }

    @Test fun lastFrameBeforeStillnessArrives() = repeat(40) { seed ->
        Sim(0.1, seed = seed).run { run(400); run(400, produce = false); assertEquals("seed $seed", id, out.last().id) }
    }

    @Test fun ignoresGarbage() {
        val a = FrameAssembler(0, send = {}, emit = { throw AssertionError() })
        val r = Random(1)
        repeat(20_000) { a.packet(r.nextBytes(r.nextInt(0, 40)).also { b -> if (b.size > 1) { b[0] = r.nextInt(3).toByte(); b[1] = 0 } }, it.toLong()) }
    }

    private fun keyPacket(stream: Int, id: Int) = ByteBuffer.allocate(Udp.VIDEO_HEADER + 10).put(Udp.VIDEO.toByte()).put(stream.toByte()).putInt(id)
        .putShort(0).putShort(1).put(1).putLong(0).put(ByteArray(10) { 3 }).array()

    @Test fun startsAtTheFirstFrameItIsGiven() {
        val out = ArrayList<Frame>()
        val a = FrameAssembler(0, send = {}, emit = { out += it }, firstFrame = 50)
        for (id in 49..52) a.packet(keyPacket(0, id), id.toLong())
        assertEquals(listOf(50, 51, 52), out.map { it.id })
    }

    @Test fun asksForAKeyframeWhileNothingArrives() {
        val sent = ArrayList<ByteArray>()
        val a = FrameAssembler(3, send = { sent += it }, emit = {}, firstFrame = 50)
        a.poll(0)
        assertEquals(1, sent.size)
        assertArrayEquals(byteArrayOf(Udp.KEYFRAME.toByte(), 3), sent[0])
        a.poll(100)
        assertEquals(1, sent.size)
        a.poll(300)
        assertEquals(2, sent.size)
    }
}
