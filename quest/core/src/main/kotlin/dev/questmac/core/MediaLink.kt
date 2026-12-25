package dev.questmac.core

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * The headset's end of the Mac's UDP link. One socket and one counter for the whole connection,
 * so no key ever sees a counter twice, however often streams restart. Each stream has its own
 * frame assembler, and only the receiving thread touches them; open and close queue up for it.
 */
class MediaLink(
    address: InetSocketAddress, keys: SessionKeys,
    private val emit: (Int, Frame) -> Unit, private val other: (Int, ByteBuffer) -> Unit,
) {
    private val socket = DatagramSocket().apply { receiveBufferSize = 4 shl 20; soTimeout = 4; connect(address) }
    private val sealer = SealKey(keys.udpQ2M)
    private val opener = SealKey(keys.udpM2Q)
    private val counter = AtomicLong()
    private val commands = ConcurrentLinkedQueue<() -> Unit>()
    private val assemblers = HashMap<Int, FrameAssembler>()
    private val counts = ConcurrentHashMap<Int, Pair<Int, Int>>()
    private val window = ReplayWindow()
    @Volatile private var stopped = false
    // Last, so the thread never sees a half-built object.
    private val worker = thread(name = "media-in", priority = Thread.MAX_PRIORITY) { run() }

    /** Starts or restarts a stream. Its frames below [firstFrame] are ignored; the old assembler is dropped. */
    fun open(stream: Int, firstFrame: Int) {
        commands += {
            assemblers[stream] = FrameAssembler(stream, send = ::send, emit = { emit(stream, it) }, firstFrame = firstFrame)
            counts[stream] = 0 to 0
        }
    }

    fun close(stream: Int) { commands += { assemblers.remove(stream) } }

    /** Seals and sends one plaintext datagram. */
    fun send(plain: ByteArray) {
        val n = counter.getAndIncrement()
        val body = sealer.seal(n, plain)
        val out = ByteBuffer.allocate(8 + body.size).putLong(n).put(body).array()
        runCatching { socket.send(DatagramPacket(out, out.size)) }
    }

    /** Lost frames and resends for one stream since it was last opened. */
    fun stats(stream: Int): Pair<Int, Int> = counts[stream] ?: (0 to 0)

    /** Lost frames and resends summed over every stream of this connection. */
    fun totals(): Pair<Int, Int> = counts.values.fold(0 to 0) { sum, c -> sum.first + c.first to sum.second + c.second }

    fun stop() {
        stopped = true
        socket.close()
        if (Thread.currentThread() !== worker) worker.join(500)
    }

    private fun run() {
        val packet = DatagramPacket(ByteArray(2048), 2048)
        var hello = 0L
        while (!stopped) {
            while (true) { val c = commands.poll() ?: break; c() }
            val now = System.nanoTime() / 1_000_000
            // Repeated so a lost hello, or a Mac that forgot us, fixes itself.
            if (now - hello > 250) { hello = now; send(Udp.hello()) }
            assemblers.forEach { (stream, a) -> a.poll(now); counts[stream] = a.lostFrames to a.resends }
            try {
                packet.length = 2048
                socket.receive(packet)
                if (packet.length < 25) continue
                val n = ByteBuffer.wrap(packet.data, 0, 8).long
                if (n < 0 || !window.fresh(n)) continue
                val plain = opener.open(n, packet.data, 8, packet.length - 8)
                // Only an authentic packet may use up its counter.
                window.mark(n)
                dispatch(plain, System.nanoTime() / 1_000_000)
            } catch (_: SocketTimeoutException) {
            } catch (_: GeneralSecurityException) { // forged or damaged; not from our Mac
            } catch (_: IOException) { if (!stopped) Thread.sleep(20) }
        }
    }

    private fun dispatch(plain: ByteArray, now: Long) {
        if (plain.size < 2) return
        when (val type = plain[0].toInt() and 0xFF) {
            Udp.VIDEO, Udp.LATEST -> assemblers[plain[1].toInt() and 0xFF]?.packet(plain, now)
            in 6..255 -> other(type, ByteBuffer.wrap(plain, 1, plain.size - 1))
        }
    }

    /** Remembers the newest counters so a copied packet is ignored even though its tag is valid. */
    private class ReplayWindow {
        // Slot n % size holds the last counter that landed there; a counter older than the window is refused.
        private val slots = LongArray(1024) { -1L }
        private var newest = -1L

        fun fresh(n: Long) = n > newest || (newest - n < slots.size && slots[(n % slots.size).toInt()] != n)

        fun mark(n: Long) {
            slots[(n % slots.size).toInt()] = n
            if (n > newest) newest = n
        }
    }
}
