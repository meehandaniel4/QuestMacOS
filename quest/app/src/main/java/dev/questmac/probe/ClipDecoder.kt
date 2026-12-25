package dev.questmac.probe

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Loops one clip through a hardware decoder at 60 fps, as if it arrived from the Mac. */
class ClipDecoder(clip: ByteArray, val width: Int, val height: Int, surface: Surface) {
    data class Sample(val fps: Double, val p50: Double, val p95: Double, val late: Int, val error: String?)

    private val units = AnnexB.accessUnits(clip)
    private val inputs = ArrayBlockingQueue<Int>(64)
    private val callbacks = HandlerThread("decoder-out").apply { start() }
    private val codec: MediaCodec
    private val feeder: Thread
    @Volatile private var stopped = false

    private val lock = Any()
    private val sentAt = HashMap<Long, Long>()
    private val latencies = ArrayList<Double>()
    private var late = 0
    private var error: String? = null
    private var since = System.nanoTime()

    init {
        val created = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
        codec = created
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height)
            val caps = created.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
            if (caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            format.setInteger("vendor.qti-ext-dec-low-latency.enable", 1) // ignored where unknown
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, 60)
            created.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(c: MediaCodec, index: Int) { inputs.offer(index) }
                override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    val now = System.nanoTime()
                    synchronized(lock) { sentAt.remove(info.presentationTimeUs)?.let { latencies += (now - it) / 1e6 } }
                    runCatching { c.releaseOutputBuffer(index, true) }
                }
                override fun onError(c: MediaCodec, e: MediaCodec.CodecException) = fail(e)
                override fun onOutputFormatChanged(c: MediaCodec, f: MediaFormat) {}
            }, Handler(callbacks.looper))
            created.configure(format, surface, null, 0)
            created.start()
        } catch (e: Exception) {
            created.release()
            callbacks.quitSafely()
            throw e
        }
        feeder = thread(name = "decoder-in") { runCatching { feed(clip) }.onFailure { if (!stopped) fail(it) } }
    }

    private fun fail(e: Throwable) { synchronized(lock) { if (error == null) error = e.message ?: e.javaClass.simpleName } }

    private fun feed(clip: ByteArray) {
        val period = 1_000_000_000L / 60
        var frame = 0L
        var due = System.nanoTime()
        while (!stopped) {
            val wait = due - System.nanoTime()
            if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait)
            else if (wait < -period) {
                // Behind schedule. Predicted frames can't be skipped, so count it and move the clock.
                synchronized(lock) { late++ }
                due = System.nanoTime()
            }
            val index = inputs.poll(500, TimeUnit.MILLISECONDS) ?: continue
            if (stopped) return
            val u = units[(frame % units.size).toInt()]
            codec.getInputBuffer(index)!!.apply { clear(); put(clip, u.offset, u.size) }
            val pts = frame * 1_000_000 / 60
            synchronized(lock) { sentAt[pts] = System.nanoTime() }
            codec.queueInputBuffer(index, 0, u.size, pts, 0)
            frame++
            due += period
        }
    }

    /** Results since the previous call. */
    fun take(): Sample = synchronized(lock) {
        val now = System.nanoTime()
        val s = latencies.sorted()
        val out = Sample(s.size * 1e9 / (now - since), Stats.percentile(s, 0.5), Stats.percentile(s, 0.95), late, error)
        latencies.clear(); late = 0; since = now
        out
    }

    fun stop() {
        stopped = true
        feeder.join()
        runCatching { codec.stop() }
        codec.release()
        callbacks.quitSafely()
    }
}
