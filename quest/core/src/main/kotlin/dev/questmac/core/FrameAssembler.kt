package dev.questmac.core

import java.nio.ByteBuffer

class Frame(val id: Int, val data: ByteArray, val key: Boolean, val shownUs: Long, val repeat: Boolean = false)

/**
 * Rebuilds video frames from packets, in order. Lost packets are asked for again. If one
 * can't be recovered in time, everything up to the next keyframe is dropped, because
 * later frames depend on the lost one and waiting would add delay.
 * Not thread safe. Times are in milliseconds from any steady clock.
 */
class FrameAssembler(
    private val stream: Int, private val giveUpMs: Long = 80, private val send: (ByteArray) -> Unit, private val emit: (Frame) -> Unit,
    /** Frames below this number belong to an earlier video and are ignored. */
    firstFrame: Int = 1,
    /** Nothing gets lost or overtaken on the way (USB), so packets are never asked for again. */
    private val reliable: Boolean = false,
) {
    private class Partial(val count: Int, val key: Boolean, val repeat: Boolean, val shownUs: Long, val since: Long) {
        val parts = arrayOfNulls<ByteArray>(count)
        var got = 0
        var highest = -1
    }

    private val frames = HashMap<Int, Partial>()
    private var next = firstFrame
    private var newest = firstFrame - 1
    private var newestAt = 0L
    private var needKey = true
    private var blockedSince = -1L
    private val askedAt = HashMap<Int, Long>()
    private var keyAskedAt = Long.MIN_VALUE / 2

    var lostFrames = 0; private set
    var resends = 0; private set

    fun packet(p: ByteArray, now: Long) {
        if (p.size < 6 || p[1].toInt() != stream) return
        val b = ByteBuffer.wrap(p, 2, p.size - 2)
        val id = b.int
        when (p[0].toInt()) {
            Udp.LATEST -> if (id > newest) { newest = id; newestAt = now }
            Udp.VIDEO -> {
                if (p.size <= Udp.VIDEO_HEADER || id < next || id > newest + 600) return
                val index = b.short.toInt() and 0xFFFF
                val count = b.short.toInt() and 0xFFFF
                val flags = b.get().toInt()
                val key = flags and 1 != 0
                val shown = b.long
                if (count == 0 || index >= count) return
                if (id > newest) { newest = id; newestAt = now }
                val f = frames.getOrPut(id) { Partial(count, key, flags and 2 != 0, shown, now) }
                if (f.count != count || f.parts[index] != null) return
                f.parts[index] = p.copyOfRange(Udp.VIDEO_HEADER, p.size)
                f.got++
                f.highest = maxOf(f.highest, index)
                deliver(now)
            }
        }
    }

    private fun deliver(now: Long) {
        val before = next
        // A complete keyframe lets us skip anything still missing before it.
        frames.entries.filter { it.value.key && it.value.got == it.value.count && it.key > next }.maxOfOrNull { it.key }?.let {
            if (needKey || frames[next].let { f -> f == null || f.got < f.count }) skipTo(it)
        }
        while (true) {
            val f = frames[next] ?: break
            if (f.got < f.count) break
            frames.remove(next)
            askedAt.remove(next)
            if (needKey && !f.key) { next++; continue }
            needKey = false
            val out = ByteArray(f.parts.sumOf { it!!.size })
            var at = 0
            f.parts.forEach { it!!.copyInto(out, at); at += it.size }
            emit(Frame(next, out, f.key, f.shownUs, f.repeat))
            next++
        }
        // The give-up timer restarts whenever a frame gets through.
        blockedSince = if (next > newest) -1 else if (next != before || blockedSince < 0) now else blockedSince
    }

    private fun skipTo(id: Int) {
        lostFrames += id - next
        next = id
        frames.keys.removeAll { it < id }
        askedAt.keys.removeAll { it < id }
        blockedSince = -1
    }

    /** Call every few milliseconds, whether or not packets arrive. */
    fun poll(now: Long) {
        if (next <= newest && blockedSince < 0) blockedSince = now
        if (!needKey && blockedSince >= 0 && now - blockedSince > giveUpMs) needKey = true
        if (needKey) {
            if (now - keyAskedAt > 250) { keyAskedAt = now; send(Udp.keyframe(stream)) }
            // Still repair a keyframe that is partly here; ignore frames that can't be shown.
            frames.keys.filter { !frames[it]!!.key && it < newest - 60 }.forEach { frames.remove(it) }
            frames.entries.filter { it.value.key }.maxByOrNull { it.key }?.let { ask(it.key, it.value, now) }
            return
        }
        for (id in next..minOf(newest, next + 8)) ask(id, frames[id], now)
    }

    private fun ask(id: Int, f: Partial?, now: Long) {
        if (reliable) return
        if (f != null && f.got == f.count) return
        if (now - (askedAt[id] ?: Long.MIN_VALUE / 2) < 12) return
        val missing = when {
            f == null -> if (now - newestAt >= 3 || newest > id) emptyList() else return
            // While a frame is still arriving, only gaps before its newest packet are losses.
            newest == id && now - f.since < 8 -> (0..f.highest).filter { f.parts[it] == null }.ifEmpty { return }
            else -> (0 until f.count).filter { f.parts[it] == null }
        }
        askedAt[id] = now
        resends++
        if (missing.isEmpty()) send(Udp.resend(stream, id, missing)) else missing.chunked(500).forEach { send(Udp.resend(stream, id, it)) }
    }
}
