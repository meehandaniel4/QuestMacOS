package dev.questmac.core

import java.io.DataInputStream
import java.io.OutputStream
import java.nio.ByteBuffer

object Msg {
    const val PING = 1
    const val PONG = 2
    const val PAIR_CONFIRMED = 10
    const val STREAM_START = 20
    const val STREAM_STOP = 21
    const val POINTER = 30
    const val SCROLL = 31
    const val KEY = 32
    const val MOUSE_MOVE = 33
    const val MOUSE_BUTTON = 34
    const val STATS = 40
    const val NOTICE = 41
    const val BYE = 42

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
            throw ProtocolException("The Mac couldn't be verified. Forget this Mac and pair again.")
        }
    }
}
