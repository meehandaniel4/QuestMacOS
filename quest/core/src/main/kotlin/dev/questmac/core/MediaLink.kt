package dev.questmac.core

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import org.json.JSONObject

/**
 * The headset's end of the Mac's UDP link. One socket and one counter for the whole connection,
 * so no key ever sees a counter twice, however often streams restart. Each stream has its own
 * frame assembler, and only the receiving thread touches them; open and close queue up for it.
 */
class MediaLink(
    address: InetSocketAddress, keys: SessionKeys,
    private val emit: (Int, Frame) -> Unit, private val other: (Int, ByteBuffer) -> Unit,
    /** Given when the Mac is on the other end of a USB cable, which only carries TCP. */
    private val cable: CableRoute? = null,
) {
    class CableRoute(val address: InetSocketAddress, val token: String)

    private val tcp: Socket? = cable?.let { route ->
        Socket().apply {
            tcpNoDelay = true
            try {
                connect(route.address, 2000)
                soTimeout = 4
                val first = JSONObject().put("t", "media").put("token", route.token).toString().toByteArray()
                getOutputStream().write(ByteBuffer.allocate(4 + first.size).putInt(first.size).put(first).array())
            } catch (e: IOException) { close(); throw e }
        }
    }
    private val inbox = ByteArray(256 * 1024)
    private var filled = 0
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
            assemblers[stream] = FrameAssembler(stream, giveUpMs = if (tcp != null) 1000 else 80, send = ::send, emit = { emit(stream, it) }, firstFrame = firstFrame, reliable = tcp != null)
            counts[stream] = 0 to 0
        }
    }

    fun close(stream: Int) { commands += { assemblers.remove(stream) } }

    /** Seals and sends one plaintext datagram. */
    fun send(plain: ByteArray) {
        val n = counter.getAndIncrement()
        val body = sealer.seal(n, plain)
        val out = ByteBuffer.allocate(8 + body.size).putLong(n).put(body).array()
        val tcp = tcp
        if (tcp != null) runCatching { synchronized(tcp) { tcp.getOutputStream().write(ByteBuffer.allocate(4 + out.size).putInt(out.size).put(out).array()) } }
        else runCatching { socket.send(DatagramPacket(out, out.size)) }
    }

    /** Lost frames and resends for one stream since it was last opened. */
    fun stats(stream: Int): Pair<Int, Int> = counts[stream] ?: (0 to 0)

    /** Lost frames and resends summed over every stream of this connection. */
    fun totals(): Pair<Int, Int> = counts.values.fold(0 to 0) { sum, c -> sum.first + c.first to sum.second + c.second }

    fun stop() {
        stopped = true
        socket.close()
        runCatching { tcp?.close() }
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
                tcp?.let { readCable(it) }
                if (tcp != null) continue
                packet.length = 2048
                socket.receive(packet)
                open(packet.data, 0, packet.length)
            } catch (_: SocketTimeoutException) {
            } catch (_: IOException) { if (!stopped) Thread.sleep(20) }
        }
    }

    private fun open(data: ByteArray, at: Int, length: Int) {
        if (length < 25) return
        try {
            val n = ByteBuffer.wrap(data, at, 8).long
            if (n < 0 || !window.fresh(n)) return
            val plain = opener.open(n, data, at + 8, length - 8)
            // Only an authentic packet may use up its counter.
            window.mark(n)
            dispatch(plain, System.nanoTime() / 1_000_000)
        } catch (_: GeneralSecurityException) { // forged or damaged; not from our Mac
        }
    }

    /** Takes what has arrived and handles every complete packet. A timeout loses nothing. */
    private fun readCable(s: Socket) {
        val got = s.getInputStream().read(inbox, filled, inbox.size - filled)
        if (got < 0) throw IOException("The cable connection ended")
        filled += got
        var at = 0
        while (filled - at >= 4) {
            val n = ByteBuffer.wrap(inbox, at, 4).int
            if (n !in 1..4096) { s.close(); throw IOException("Bad packet length") }
            if (filled - at - 4 < n) break
            open(inbox, at + 4, n)
            at += 4 + n
        }
        inbox.copyInto(inbox, 0, at, filled)
        filled -= at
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
