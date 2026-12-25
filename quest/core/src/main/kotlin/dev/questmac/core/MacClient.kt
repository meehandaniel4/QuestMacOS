package dev.questmac.core

import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import org.json.JSONObject

data class StreamInfo(val stream: Int, val width: Int, val height: Int, val fps: Int, val name: String, val udpPort: Int)

/** One connection to a Mac. Callbacks arrive on background threads. */
class MacClient(
    private val address: InetSocketAddress, private val me: Identity, private val knownMac: String?,
    private val secrets: SecretStore, private val events: Events,
) {
    interface Events {
        /** First connection: show the code and call confirmPairing() if the person says it matches. */
        fun onPairing(mac: Identity, code: String)
        fun onConnected(mac: Identity)
        fun onStream(info: StreamInfo)
        fun onStreamStop(stream: Int)
        fun onFrame(stream: Int, frame: Frame)
        fun onNotice(text: String)
        /** Always the last callback, exactly once. */
        fun onClosed(reason: String)
    }

    private val socket = Socket()
    private lateinit var pipe: FramePipe
    private lateinit var keys: SessionKeys
    private lateinit var mac: Identity
    @Volatile private var closed = false
    @Volatile private var closeReason: String? = null
    private var iConfirmed = false
    private var macConfirmed = false
    private var connected = false
    private val outbox = LinkedBlockingQueue<ByteArray>()
    @Volatile private var video: VideoReceiver? = null
    @Volatile private var verified = false
    private val clock = ClockSync()
    // One for the whole connection: a key must never be used twice with the same counter.
    private val udpCounter = AtomicLong()
    /** The Mac ended the session on purpose, so don't reconnect by yourself. */
    @Volatile var endedByMac = false; private set

    val roundTripMs get() = clock.bestRttUs / 1000.0
    val lostFrames get() = video?.assembler?.lostFrames ?: 0
    val resends get() = video?.assembler?.resends ?: 0

    /** Now, on the Mac's clock. */
    fun macTimeUs() = nowUs() + clock.offsetUs

    fun start() { thread(name = "mac-link") { run() } }

    private fun run() {
        val reason = try {
            socket.tcpNoDelay = true
            socket.connect(address, 4000)
            socket.soTimeout = 4000
            pipe = FramePipe(DataInputStream(socket.getInputStream().buffered()), socket.getOutputStream())
            val h = ClientHandshake(me, knownMac, secrets)
            pipe.write(h.hello())
            pipe.write(h.finish(pipe.read()))
            mac = h.mac
            keys = h.session
            pipe.secure(keys.tcpQ2M, keys.tcpM2Q)
            thread(name = "mac-send") { sendLoop() }
            thread(name = "mac-ping") { pingLoop() }
            if (keys.paired) connect() else events.onPairing(mac, keys.code)
            while (true) handle(pipe.read())
            @Suppress("UNREACHABLE_CODE") ""
        } catch (e: SocketTimeoutException) {
            if (this::pipe.isInitialized) "The Mac stopped responding. It may be asleep or on another network." else "Couldn't reach the Mac. Check that both are on the same Wi-Fi."
        } catch (e: java.net.ConnectException) {
            "Couldn't reach the Mac. Check that QuestMac is running on it."
        } catch (e: IOException) {
            // It hung up before a single readable message: its half of the pairing is gone or different.
            if (this::keys.isInitialized && keys.paired && !verified) "The pairing with this Mac no longer matches. Choose Try again to pair again."
            else "The Mac closed the connection."
        } catch (e: Exception) { e.message ?: "The connection failed." }
        shutdown()
        events.onClosed(closeReason ?: reason)
    }

    private fun connect() {
        if (connected) return
        connected = true
        events.onConnected(mac)
    }

    fun confirmPairing() = synchronized(this) {
        if (iConfirmed || closed) return
        iConfirmed = true
        send(Msg.pairConfirmed())
        finishPairing()
    }

    private fun finishPairing() {
        if (!iConfirmed || !macConfirmed || connected) return
        secrets.save(mac.id, mac.name, keys.pairSecret)
        connect()
    }

    private fun handle(m: ByteArray) {
        verified = true
        val b = ByteBuffer.wrap(m, 1, m.size - 1)
        when (m[0].toInt()) {
            Msg.PONG -> clock.pong(b.long, b.long, nowUs())
            Msg.PAIR_CONFIRMED -> synchronized(this) { macConfirmed = true; finishPairing() }
            Msg.STREAM_START -> if (connected) {
                val j = JSONObject(String(m, 1, m.size - 1))
                val info = StreamInfo(j.getInt("stream"), j.getInt("width"), j.getInt("height"), j.getInt("fps"), j.getString("name"), j.getInt("udpPort"))
                video?.stop()
                events.onStream(info)
                video = VideoReceiver(InetSocketAddress(socket.inetAddress, info.udpPort), info.stream, keys, udpCounter) { events.onFrame(info.stream, it) }
            }
            Msg.STREAM_STOP -> { video?.stop(); video = null; events.onStreamStop(m[1].toInt()) }
            Msg.BYE -> { endedByMac = true; close(JSONObject(String(m, 1, m.size - 1)).getString("text")) }
            Msg.NOTICE -> events.onNotice(JSONObject(String(m, 1, m.size - 1)).getString("text"))
        }
    }

    fun send(m: ByteArray) { if (!closed) outbox.offer(m) }
    fun requestKeyframe() { video?.requestKeyframe() }

    fun close(reason: String = "Disconnected.") {
        closeReason = reason
        shutdown()
    }

    private fun shutdown() {
        closed = true
        runCatching { socket.close() }
        outbox.offer(ByteArray(0))
        video?.stop()
    }

    private fun sendLoop() {
        try { while (!closed) outbox.take().let { if (it.isNotEmpty()) pipe.write(it) } } catch (_: IOException) { runCatching { socket.close() } }
    }

    private fun pingLoop() {
        var n = 0
        while (!closed) {
            send(Msg.ping(nowUs()))
            Thread.sleep(if (n++ < 10) 100 else 1000) // settle the clock quickly
        }
    }

    companion object { fun nowUs() = System.nanoTime() / 1000 }
}

/** Estimates the Mac's clock from the ping with the shortest round trip. */
class ClockSync {
    private val recent = ArrayDeque<Pair<Long, Long>>()
    @Volatile var offsetUs = 0L; private set
    @Volatile var bestRttUs = 0L; private set

    @Synchronized fun pong(sent: Long, macTime: Long, now: Long) {
        recent.addLast(now - sent to macTime - (sent + now) / 2)
        if (recent.size > 30) recent.removeFirst()
        val best = recent.minBy { it.first }
        bestRttUs = best.first
        offsetUs = best.second
    }
}

class VideoReceiver(address: InetSocketAddress, private val stream: Int, keys: SessionKeys, private val counter: AtomicLong, emit: (Frame) -> Unit) {
    private val socket = DatagramSocket().apply { receiveBufferSize = 4 shl 20; soTimeout = 4; connect(address) }
    private val sealer = SealKey(keys.udpQ2M)
    private val opener = SealKey(keys.udpM2Q)
    @Volatile private var stopped = false
    val assembler = FrameAssembler(stream, send = ::send, emit = emit)
    private val worker = thread(name = "video-in", priority = Thread.MAX_PRIORITY) { run() }

    private fun send(plain: ByteArray) {
        val n = counter.getAndIncrement()
        val body = sealer.seal(n, plain)
        val out = ByteBuffer.allocate(8 + body.size).putLong(n).put(body).array()
        runCatching { socket.send(DatagramPacket(out, out.size)) }
    }

    fun requestKeyframe() = send(Udp.keyframe(stream))

    private fun run() {
        val packet = DatagramPacket(ByteArray(2048), 2048)
        var hello = 0L
        while (!stopped) {
            val now = System.nanoTime() / 1_000_000
            // Repeated so a lost hello, or a Mac that forgot us, fixes itself.
            if (now - hello > 250) { hello = now; send(Udp.hello()) }
            assembler.poll(now)
            try {
                packet.length = 2048
                socket.receive(packet)
                if (packet.length < 25) continue
                val n = ByteBuffer.wrap(packet.data).long
                assembler.packet(opener.open(n, packet.data, 8, packet.length - 8), System.nanoTime() / 1_000_000)
            } catch (_: SocketTimeoutException) {
            } catch (_: java.security.GeneralSecurityException) { // not from our Mac
            } catch (_: IOException) { if (!stopped) Thread.sleep(20) }
        }
    }

    fun stop() {
        stopped = true
        socket.close()
        if (Thread.currentThread() !== worker) worker.join(500)
    }
}
