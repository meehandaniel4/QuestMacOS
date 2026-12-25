package dev.questmac

import android.view.Surface
import dev.questmac.core.Frame
import dev.questmac.core.MacClient
import dev.questmac.core.Problem
import dev.questmac.core.StreamInfo
import dev.questmac.core.SwapState
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * One decoder and one compositor layer per monitor. A new video is prepared on a layer of its own
 * and takes over once it has a picture.
 *
 * State belongs to the XR thread. Decoder threads queue work for the next poll(), and
 * submit() reads a map that is replaced, never changed.
 */
class VideoLayers(private val xr: () -> XrHost, private val note: (String) -> Unit) {
    /** A layer and the decoder that writes into it. */
    private class Tile(val layer: Int, var info: StreamInfo, var client: MacClient) {
        var surface: Surface? = null
        var decoder: VideoDecoder? = null
        /** An old decoder may still write to the surface; [next] runs when it no longer does. */
        var busy = false
        var next: (() -> Unit)? = null
    }

    private class Slot { val swap = SwapState(); val tiles = HashMap<Int, Tile>() }
    private class Route(val decoder: VideoDecoder?, val first: Int)

    private val slots = HashMap<Int, Slot>()
    private val broken = HashSet<Int>()
    private val done = ConcurrentLinkedQueue<() -> Unit>()
    /** Per stream, the route to try first, then the one for older frames. */
    @Volatile private var routes: Map<Int, List<Route>> = emptyMap()
    private var nextLayer = FIRST_LAYER

    private val aliveLock = Object()
    private var alive = 0

    /** Every monitor that has a video, or is getting one. */
    val streams: Set<Int> get() = slots.keys.toSet()

    /** Starts showing a video, or replaces the one this monitor has. */
    fun open(info: StreamInfo, client: MacClient) {
        broken -= info.stream
        val slot = slots.getOrPut(info.stream) { Slot() }
        val old = slot.swap.shown?.let(slot.tiles::get)
        if (old?.surface != null && old.info.width == info.width && old.info.height == info.height && old.info.codec == info.codec) {
            slot.swap.reuse()?.let { discard(slot, it) }
            old.info = info
            old.client = client
            free(old) { start(slot, old) }
        } else {
            val tile = Tile(nextLayer++, info, client)
            slot.tiles[tile.layer] = tile
            slot.swap.open(tile.layer)?.let { discard(slot, it) }
            xr().createSurface(tile.layer, info.width, info.height)
        }
        publish()
    }

    fun close(stream: Int) {
        val slot = slots.remove(stream) ?: return
        slot.swap.close().forEach { discard(slot, it) }
        publish()
    }

    /** Any thread. Frames nobody is ready for are dropped; a decoder asks for a keyframe when it starts. */
    fun submit(stream: Int, frame: Frame) {
        routes[stream]?.firstOrNull { frame.id >= it.first }?.decoder?.submit(frame)
    }

    fun onSurface(id: Int, surface: Surface) {
        val (slot, tile) = find(id) ?: return // replaced or closed meanwhile; its layer is already going
        tile.surface = surface
        start(slot, tile)
        publish()
    }

    fun onSurfaceFailed(id: Int, why: String) {
        QuestLog.write(why)
        val (slot, tile) = find(id) ?: return
        giveUp(slot, tile)
    }

    /** The layer showing this monitor, or null while there is no picture. */
    fun layer(stream: Int): Int? = slots[stream]?.swap?.shown
    fun shownInfo(stream: Int): StreamInfo? = slots[stream]?.let { it.tiles[it.swap.shown] }?.info
    /** True when this headset couldn't show it, until the Mac starts it again. */
    fun failed(stream: Int): Boolean = stream in broken

    fun takeDelays(): Map<Int, List<Double>> = slots.mapNotNull { (stream, slot) ->
        slot.tiles[slot.swap.shown]?.decoder?.let { stream to it.takeDelays() }
    }.toMap()

    /** Each frame: finish swaps and clean up. */
    fun poll() {
        while (true) (done.poll() ?: break)()
        var changed = false
        for (slot in slots.values) if (slot.swap.poll { old -> old?.let { discard(slot, it) } }) changed = true
        if (changed) publish()
    }

    /** Returns when nothing writes to a surface any more, or after 2 s. */
    fun closeAll() {
        routes = emptyMap()
        val tiles = slots.values.flatMap { it.tiles.values }
        slots.clear()
        broken.clear()
        // All at once, so several monitors take no longer than the slowest one.
        tiles.forEach { t -> free(t) {} }
        val end = System.nanoTime() + 2_000_000_000
        synchronized(aliveLock) {
            while (alive > 0) {
                val left = (end - System.nanoTime()) / 1_000_000
                if (left <= 0) { QuestLog.write("A decoder did not stop in time"); break }
                aliveLock.wait(left)
            }
        }
        // Finish the clean-up of layers that were already going, then remove the rest.
        while (true) (done.poll() ?: break)()
        tiles.forEach { xr().destroy(it.layer) }
    }

    private fun find(layer: Int): Pair<Slot, Tile>? {
        for (slot in slots.values) slot.tiles[layer]?.let { return slot to it }
        return null
    }

    private fun start(slot: Slot, tile: Tile) {
        val surface = tile.surface ?: return
        val i = tile.info
        val client = tile.client
        val d = VideoDecoder(i.width, i.height, surface, i.codec, i.fps) { client.requestKeyframe(i.stream) }
        synchronized(aliveLock) { alive++ }
        d.macTimeUs = client::macTimeUs
        d.onFirstFrame = { done += { if (tile.decoder === d) slot.swap.firstFrame(tile.layer) } }
        d.onFailed = { why -> done += { if (tile.decoder === d) { QuestLog.write("Decoder gave up: $why"); giveUp(slot, tile) } } }
        tile.decoder = d
        publish()
    }

    private fun giveUp(slot: Slot, tile: Tile) {
        val stream = tile.info.stream
        if (slot.swap.failed(tile.layer)) discard(slot, tile.layer) else free(tile) {}
        publish()
        tile.client.closeStream(stream)
        if (broken.add(stream)) note(FULL)
    }

    private fun discard(slot: Slot, layer: Int) {
        val tile = slot.tiles.remove(layer) ?: return
        free(tile) { xr().destroy(layer) }
    }

    /** Stops the tile's decoder without waiting, then runs [then] on the XR thread. The newest [then] wins. */
    private fun free(tile: Tile, then: () -> Unit) {
        tile.next = then
        if (tile.busy) return
        val d = tile.decoder
        tile.decoder = null
        fun finish() { tile.busy = false; val n = tile.next; tile.next = null; n?.invoke() }
        if (d == null) { finish(); return }
        tile.busy = true
        d.release {
            done += ::finish
            synchronized(aliveLock) { alive--; aliveLock.notifyAll() }
        }
    }

    private fun publish() {
        routes = slots.mapValues { (_, slot) ->
            // The new video first: its frames have the higher numbers.
            listOfNotNull(slot.swap.coming, slot.swap.shown).mapNotNull(slot.tiles::get).map { Route(it.decoder, it.info.firstFrame) }
        }
    }

    companion object {
        private const val FIRST_LAYER = 1000
        val FULL = Problem.TOO_MANY_PICTURES.says("This headset can't show another monitor right now. Remove one or make one smaller.")
    }
}
