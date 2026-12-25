package dev.questmac

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import dev.questmac.core.Frame
import dev.questmac.core.MacClient

/** Hardware decoder that shows every frame as soon as it is ready. */
class VideoDecoder(
    private val width: Int, private val height: Int, private val surface: Surface,
    codecName: String = "hevc", private val fps: Int = 60,
    /** Called when frames were lost here and decoding must restart from a keyframe. */
    private val needKeyframe: () -> Unit,
) {
    private val thread = HandlerThread("decoder", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)

    // Only touched on the decoder thread.
    private var codec: MediaCodec? = null
    private val inputs = ArrayDeque<Int>()
    private val waiting = ArrayDeque<Frame>()
    private val shownAt = HashMap<Long, Long>()
    private var pts = 0L
    private var failures = 0
    private var shownAny = false
    private val mime = if (codecName == "h264") MediaFormat.MIMETYPE_VIDEO_AVC else MediaFormat.MIMETYPE_VIDEO_HEVC

    /** Called once, on the decoder thread, when the first picture went to the surface. */
    @Volatile var onFirstFrame: (() -> Unit)? = null
    /** Called once, on the decoder thread, when decoding keeps failing and it gives up. */
    @Volatile var onFailed: ((String) -> Unit)? = null

    // Nothing can be shown until a keyframe arrives, and a request can get lost.
    private val nag = object : Runnable {
        override fun run() { if (codec == null && failures < GIVE_UP) needKeyframe(); handler.postDelayed(this, 300) }
    }
    init { handler.post(nag) }

    private val lock = Any()
    private val delays = ArrayList<Double>()
    @Volatile var macTimeUs: () -> Long = { MacClient.nowUs() }

    fun submit(f: Frame) { handler.post { accept(f) } }

    private fun accept(f: Frame) {
        if (codec == null) {
            if (!f.key || failures >= GIVE_UP) return
            try { open() } catch (e: Exception) { failed(e); return }
        }
        // Frames depend on each other, so never skip one: if we fall far behind, start over.
        if (waiting.size > 12) { restart(); if (!f.key) return; accept(f); return }
        waiting += f
        feed()
    }

    private fun open() {
        val c = MediaCodec.createDecoderByType(mime)
        try {
            val format = MediaFormat.createVideoFormat(mime, width, height)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 shl 20)
            val caps = c.codecInfo.getCapabilitiesForType(mime)
            if (caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            format.setInteger("vendor.qti-ext-dec-low-latency.enable", 1) // ignored where unknown
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            c.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(mc: MediaCodec, index: Int) { if (mc === codec) { inputs += index; feed() } }
                override fun onOutputBufferAvailable(mc: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    if (mc !== codec) return
                    mc.releaseOutputBuffer(index, true)
                    failures = 0
                    if (!shownAny) { shownAny = true; onFirstFrame?.invoke() }
                    shownAt.remove(info.presentationTimeUs)?.let { synchronized(lock) { delays += (macTimeUs() - it) / 1000.0 } }
                }
                override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) { if (mc === codec) failed(e) }
                override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {}
            }, handler)
            c.configure(format, surface, null, 0)
            codec = c
            c.start()
        } catch (e: Exception) { codec = null; c.release(); throw e }
    }

    private fun feed() {
        val c = codec ?: return
        while (inputs.isNotEmpty() && waiting.isNotEmpty()) {
            val f = waiting.removeFirst()
            try {
                val index = inputs.removeFirst()
                val buffer = c.getInputBuffer(index)!!
                if (buffer.capacity() < f.data.size) { failed(IllegalStateException("Frame too big: ${f.data.size}")); return }
                buffer.clear()
                buffer.put(f.data)
                pts += 1000 // unique and increasing is all the decoder needs
                if (!f.repeat) shownAt[pts] = f.shownUs
                if (shownAt.size > 120) shownAt.clear()
                c.queueInputBuffer(index, 0, f.data.size, pts, if (f.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            } catch (e: IllegalStateException) { failed(e); return }
        }
    }

    private fun failed(e: Exception) {
        android.util.Log.w("QuestMac", "Decoder: $e")
        close()
        if (++failures == GIVE_UP) onFailed?.invoke(e.message ?: "The decoder stopped")
    }

    private fun restart() { close(); needKeyframe() }

    private fun close() {
        val c = codec
        codec = null
        inputs.clear(); waiting.clear(); shownAt.clear()
        runCatching { c?.stop() }
        c?.release()
    }

    /** Delays from the Mac showing a frame to it leaving the decoder, since the last call. */
    fun takeDelays(): List<Double> = synchronized(lock) { delays.sorted().also { delays.clear() } }

    /** Ends decoding without waiting. [done] runs on the decoder thread once nothing writes to the surface. Call it once. */
    fun release(done: () -> Unit) {
        handler.post { handler.removeCallbacks(nag); close(); done(); thread.quitSafely() }
    }

    /** Returns once nothing writes to the surface any more. */
    fun stop() { release {}; thread.join() }

    private companion object { const val GIVE_UP = 10 }
}
