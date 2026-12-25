package dev.questmac.core

import java.io.DataInputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import org.json.JSONArray
import org.json.JSONObject

object Msg {
    const val PING = 1
    const val PONG = 2
    const val PAIR_CONFIRMED = 10
    const val STREAM_START = 20
    const val STREAM_STOP = 21
    const val MEDIA = 22
    const val POINTER = 30
    const val SCROLL = 31
    const val KEY = 32
    const val MOUSE_MOVE = 33
    const val MOUSE_BUTTON = 34
    const val STATS = 40
    const val NOTICE = 41
    const val BYE = 42
    const val MONITORS = 50
    const val MONITOR_STATE = 51
    const val VIEW = 52
    const val ACTIVE = 53
    const val MAC_STATUS = 65
    const val LOG = 70

    private fun build(type: Int, size: Int, fill: ByteBuffer.() -> Unit): ByteArray =
        ByteBuffer.allocate(1 + size).put(type.toByte()).apply(fill).array()

    fun ping(us: Long) = build(PING, 8) { putLong(us) }
    fun pairConfirmed() = build(PAIR_CONFIRMED, 0) {}
    fun pointer(stream: Int, kind: Int, button: Int, u: Float, v: Float) =
        build(POINTER, 11) { put(stream.toByte()).put(kind.toByte()).put(button.toByte()).putFloat(u).putFloat(v) }
    fun scroll(dx: Float, dy: Float) = build(SCROLL, 8) { putFloat(dx).putFloat(dy) }
    fun key(code: Int, state: Int) = build(KEY, 3) { putShort(code.toShort()).put(state.toByte()) }
    fun mouseMove(dx: Float, dy: Float) = build(MOUSE_MOVE, 8) { putFloat(dx).putFloat(dy) }
    fun mouseButton(button: Int, down: Boolean) = build(MOUSE_BUTTON, 2) { put(button.toByte()).put(if (down) 1 else 0) }
    fun stats(json: String) = json.toByteArray().let { build(STATS, it.size) { put(it) } }

    /** The complete wanted state. [spots] places each monitor on the Mac's desktop; id 0 is the Mac's own screen. */
    fun monitors(rev: Int, layout: Layout, primary: Int, spots: List<Arrange.Spot>, main: Boolean): ByteArray {
        val at = spots.associateBy { it.id }
        fun entry(id: Int, name: String, w: Int, h: Int, hidden: Boolean) = JSONObject().put("id", id).put("name", name)
            .put("w", w).put("h", h).put("x", at[id]?.x ?: 0).put("y", at[id]?.y ?: 0).put("hidden", hidden)
        val list = layout.monitors.map { entry(it.id, it.name, it.points.width, it.points.height, it.hidden) } +
            listOfNotNull(if (main) entry(MonitorSpec.MAIN, "Main Screen", 0, 0, false) else null)
        return json(MONITORS, JSONObject().put("rev", rev).put("primary", primary).put("main", main).put("monitors", JSONArray(list)))
    }

    /** Level per monitor: 0 not visible, 1 far out of view, 2 in view, 3 looked at. */
    fun view(levels: Map<Int, Int>): ByteArray = build(VIEW, 1 + levels.size * 2) {
        put(levels.size.toByte())
        levels.forEach { (id, level) -> put(id.toByte()).put(level.toByte()) }
    }

    fun bye(reason: String, text: String = ""): ByteArray = json(BYE, JSONObject().put("reason", reason).put("text", text))

    /** Lines of the headset's own log. [first] when they replace what the Mac has. */
    fun log(first: Boolean, text: ByteArray): ByteArray = byteArrayOf(LOG.toByte(), if (first) 1 else 0) + text

    fun json(type: Int, body: JSONObject): ByteArray = byteArrayOf(type.toByte()) + body.toString().toByteArray(Charsets.UTF_8)
}

object Udp {
    const val VIDEO = 1
    const val LATEST = 2
    const val HELLO = 3
    const val RESEND = 4
    const val KEYFRAME = 5
    const val VIDEO_HEADER = 19

    fun hello() = byteArrayOf(HELLO.toByte())
    fun keyframe(stream: Int) = byteArrayOf(KEYFRAME.toByte(), stream.toByte())
    fun resend(stream: Int, frame: Int, indexes: List<Int>): ByteArray =
        ByteBuffer.allocate(6 + indexes.size * 2).put(RESEND.toByte()).put(stream.toByte()).putInt(frame)
            .apply { indexes.forEach { putShort(it.toShort()) } }.array()
}

/** Length-prefixed frames, sealed once keys are set. One reader and any number of writers. */
class FramePipe(private val input: DataInputStream, private val output: OutputStream) {
    private var send: SealKey? = null
    private var receive: SealKey? = null
    private var sent = 0L
    private var received = 0L

    fun secure(sendKey: ByteArray, receiveKey: ByteArray) {
        synchronized(output) { send = SealKey(sendKey) }
        receive = SealKey(receiveKey)
    }

    fun write(payload: ByteArray) = synchronized(output) {
        val body = send?.seal(sent++, payload) ?: payload
        // One write, so TCP_NODELAY sends one packet.
        output.write(ByteBuffer.allocate(4 + body.size).putInt(body.size).put(body).array())
        output.flush()
    }

    fun read(): ByteArray {
        val n = input.readInt()
        if (n !in 1..(1 shl 20)) throw ProtocolException("Bad message length")
        val body = ByteArray(n).also(input::readFully)
        val key = receive ?: return body
        return try { key.open(received++, body) } catch (e: java.security.GeneralSecurityException) {
            throw ProtocolException(Problem.PAIRING_LOST.says("The Mac couldn't be verified. Forget this Mac and pair again."))
        }
    }
}
