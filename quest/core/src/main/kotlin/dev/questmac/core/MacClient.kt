package dev.questmac.core

import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import org.json.JSONObject

data class StreamInfo(val stream: Int, val width: Int, val height: Int, val fps: Int, val name: String, val firstFrame: Int = 1, val codec: String = "hevc")

/** One connection to a Mac. Callbacks arrive on background threads. */
class MacClient(
    private val address: InetSocketAddress, private val me: Identity, private val knownMac: String?,
    private val secrets: SecretStore, private val events: Events,
    /** Where the Mac answers when a USB cable connects both. Tried first. */
    private val cable: InetSocketAddress? = null,
) {
    interface Events {
        /** First connection: show the code and call confirmPairing() if the person says it matches. */
        fun onPairing(mac: Identity, code: String)
        fun onConnected(mac: Identity)
        fun onStream(info: StreamInfo)
        fun onStreamStop(stream: Int)
        fun onFrame(stream: Int, frame: Frame)
        fun onNotice(text: String)
        fun onMonitors(state: MacMonitors) {}
        fun onStatus(status: MacStatus) {}
        /** The monitor under the Mac's cursor, or null for none. */
        fun onActive(monitor: Int?) {}
        /** UDP types 6 and up, on the receiving thread. [body] starts after the type byte. */
        fun onMedia(type: Int, body: ByteBuffer) {}
        /** Every type the client doesn't handle itself, without the type byte. */
        fun onMessage(type: Int, body: ByteArray) {}
        /** Always the last callback, exactly once. [bye] is the reason of a goodbye sent or received, null for a dropout. */
        fun onClosed(reason: String, bye: String?)
    }

    @Volatile private var socket = Socket()
    /** True when this connection runs over the USB cable. */
    @Volatile var onCable = false; private set
    private lateinit var pipe: FramePipe
    private lateinit var keys: SessionKeys
    private lateinit var mac: Identity
    @Volatile private var closed = false
    @Volatile private var closeReason: String? = null
    @Volatile private var byeReason: String? = null
    @Volatile private var secure = false
    private var iConfirmed = false
    private var macConfirmed = false
    private var connected = false
    private val outbox = LinkedBlockingQueue<ByteArray>()
    /** Opened when the Mac sends its media port. Lives until the connection closes. */
    @Volatile private var media: MediaLink? = null
    /** Streams the Mac started before [media] existed: stream to first frame. */
    private val waiting = HashMap<Int, Int>()
    @Volatile private var verified = false
    private val clock = ClockSync()
    /** The Mac ended the session on purpose, so don't reconnect by yourself. */
    @Volatile var endedByMac = false; private set

    val roundTripMs get() = clock.bestRttUs / 1000.0
    val lostFrames get() = media?.totals()?.first ?: 0
    val resends get() = media?.totals()?.second ?: 0

    /** Now, on the Mac's clock. */
    fun macTimeUs() = nowUs() + clock.offsetUs

    fun start() { thread(name = "mac-link") { run() } }

    private fun run() {
        val reason = try {
            reach()
            socket.tcpNoDelay = true
            socket.soTimeout = 4000
            pipe = FramePipe(DataInputStream(socket.getInputStream().buffered()), socket.getOutputStream())
            val h = ClientHandshake(me, knownMac, secrets)
            pipe.write(h.hello())
            pipe.write(h.finish(pipe.read()))
            mac = h.mac
            keys = h.session
            pipe.secure(keys.tcpQ2M, keys.tcpM2Q)
            secure = true
            thread(name = "mac-send") { sendLoop() }
            thread(name = "mac-ping") { pingLoop() }
            if (keys.paired) connect() else events.onPairing(mac, keys.code)
            while (!closed) handle(pipe.read())
            "Disconnected."
        } catch (e: SocketTimeoutException) {
            if (this::pipe.isInitialized) Problem.MAC_SILENT.says("The Mac stopped responding. It may be asleep or on another network.") else Problem.MAC_UNREACHABLE.says("Couldn't reach the Mac. Check that both are on the same Wi-Fi.")
        } catch (e: java.net.ConnectException) {
            Problem.APP_NOT_RUNNING.says("Couldn't reach the Mac. Check that QuestMac is running on it.")
        } catch (e: IOException) {
            // It hung up before a single readable message: its half of the pairing is gone or different.
            if (this::keys.isInitialized && keys.paired && !verified) Problem.PAIRING_LOST.says("The pairing with this Mac no longer matches. Choose Try again to pair again.")
            else Problem.MAC_HUNG_UP.says("The Mac closed the connection.")
        } catch (e: ProtocolException) { e.message!! } catch (e: Exception) { Problem.CONNECTION.says("The connection failed: ${e.message ?: e}") }
        end(reason, null)
        shutdown()
        events.onClosed(closeReason ?: reason, byeReason)
    }

    private fun reach() {
        if (cable != null) {
            try { socket.connect(cable, 500); onCable = true; return } catch (_: IOException) { runCatching { socket.close() } }
            socket = Socket()
            // close() may have run on the old one.
            if (closed) throw IOException("Closed")
        }
        socket.connect(address, 4000)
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
        val type = m[0].toInt() and 0xFF
        when (type) {
            Msg.PONG -> ByteBuffer.wrap(m, 1, m.size - 1).let { clock.pong(it.long, it.long, nowUs()) }
            Msg.PAIR_CONFIRMED -> synchronized(this) { macConfirmed = true; finishPairing() }
            Msg.STREAM_START -> if (connected) streamStart(json(m))
            Msg.STREAM_STOP -> { val s = m[1].toInt() and 0xFF; media?.close(s); waiting.remove(s); events.onStreamStop(s) }
            Msg.MEDIA -> json(m).let { openMedia(it.getInt("udpPort"), it.optString("token")) }
            Msg.BYE -> {
                val j = runCatching { json(m) }.getOrDefault(JSONObject())
                val why = j.optString("reason", "user")
                endedByMac = true
                end(j.optString("text").ifEmpty { byeText(why) }, why)
            }
            Msg.NOTICE -> events.onNotice(json(m).getString("text"))
            Msg.MONITOR_STATE -> parsed(m, MacMonitors::parse)?.let { events.onMonitors(it) }
            Msg.ACTIVE -> if (m.size >= 2) (m[1].toInt() and 0xFF).let { events.onActive(if (it == 255) null else it) }
            Msg.MAC_STATUS -> parsed(m, MacStatus::parse)?.let { events.onStatus(it) }
            else -> events.onMessage(type, m.copyOfRange(1, m.size))
        }
    }

    private fun json(m: ByteArray) = JSONObject(String(m, 1, m.size - 1, Charsets.UTF_8))
    /** Null when the message is damaged; the message is dropped, the connection stays. */
    private fun <T> parsed(m: ByteArray, parse: (JSONObject) -> T): T? = try { parse(json(m)) } catch (_: Exception) { null }

    private fun streamStart(j: JSONObject) {
        val info = StreamInfo(j.getInt("stream"), j.getInt("width"), j.getInt("height"), j.getInt("fps"), j.optString("name", "Monitor"), j.optInt("firstFrame", 1), j.optString("codec", "hevc"))
        events.onStream(info)
        // Opened after onStream, so the surface is ready before the first frame arrives.
        val link = media
        if (link != null) link.open(info.stream, info.firstFrame) else waiting[info.stream] = info.firstFrame
    }

    private fun openMedia(port: Int, token: String) {
        // Once per connection: a second link would start its counter at 0 again with the same key.
        if (media != null) return
        val link = MediaLink(InetSocketAddress(socket.inetAddress, port), keys, { s, f -> events.onFrame(s, f) }, { t, b -> events.onMedia(t, b) },
            if (onCable) MediaLink.CableRoute(cable!!, token) else null)
        media = link
        waiting.forEach { (stream, first) -> link.open(stream, first) }
        waiting.clear()
        // close() may have run before media was set; stop here too, then one of the two always does it.
        if (closed) link.stop()
    }

    private fun byeText(reason: String) = when (reason) {
        "replaced" -> "Another headset connected to this Mac."
        "forgotten" -> "This headset was removed on the Mac. Pair it again to use it."
        "paused" -> "Paused on the Mac."
        else -> "Disconnected on the Mac."
    }

    fun send(m: ByteArray) { if (!closed) outbox.offer(m) }

    /** Asks the Mac for a fresh keyframe on one stream. */
    fun requestKeyframe(stream: Int) { media?.send(Udp.keyframe(stream)) }

    /** One plaintext datagram over the UDP link, for the microphone. */
    fun sendMedia(plain: ByteArray) { media?.send(plain) }

    /** The headset no longer wants this stream's packets. */
    fun closeStream(stream: Int) { media?.close(stream) }

    /** Lost frames and resends for one stream. */
    fun stats(stream: Int): Pair<Int, Int> = media?.stats(stream) ?: (0 to 0)

    /**
     * Ends the connection. With [bye] given, the Mac hears why first; the write gets at most 200 ms,
     * because the UI and XR threads call this.
     */
    fun close(reason: String = "Disconnected.", bye: String? = "user") {
        if (!end(reason, bye)) return
        if (bye != null && secure) thread(name = "mac-bye", isDaemon = true) { runCatching { pipe.write(Msg.bye(bye)) } }.join(200)
        shutdown()
    }

    /** The first end wins: its reason and goodbye are the ones reported. */
    private fun end(reason: String, bye: String?): Boolean = synchronized(this) {
        if (closed) return false
        closed = true
        closeReason = reason
        byeReason = bye
        true
    }

    private fun shutdown() {
        closed = true
        runCatching { socket.close() }
        outbox.offer(ByteArray(0))
        media?.stop()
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
