package dev.questmac.probe

import android.app.Activity
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread

/** Phase 0 test: how many monitors can this headset decode and show at once, and for how long? */
class MainActivity : Activity() {
    private val layout = Layout.probe()
    private val panel = layout.lastIndex
    private lateinit var report: File
    private var tester: Thread? = null
    @Volatile private var alive = true

    private external fun nativeStart(layers: FloatArray)
    private external fun nativeStop()
    private external fun nativeSetVisible(mask: Int)
    private external fun nativeIsFocused(): Boolean

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        report = File(getExternalFilesDir(null), "quest-report.txt").apply { writeText("") }
        note("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, build ${Build.DISPLAY}")
        describeDecoders()
        System.loadLibrary("questmac")
        nativeStart(layout.flatMap { it.pack().toList() }.toFloatArray())
    }

    override fun onDestroy() {
        nativeStop()
        super.onDestroy()
    }

    // Called from the OpenXR thread.
    @Suppress("unused") fun onNote(text: String) = note(text)

    @Suppress("unused") fun onSurfaces(surfaces: Array<Surface>) {
        tester = thread(name = "tester") {
            try { runTest(surfaces) } catch (_: InterruptedException) { } catch (e: Exception) { note("TEST FAILED: $e") }
        }
    }

    /** Must not return until nothing writes to the surfaces any more. */
    @Suppress("unused") fun onSurfacesLost() {
        alive = false
        tester?.interrupt()
        tester?.join()
    }

    @Suppress("unused") fun onXrEnded(error: String?) {
        error?.let { note("STOPPED: $it") }
        runOnUiThread { finish() }
    }

    private fun describeDecoders() {
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (info.isEncoder || !info.isHardwareAccelerated || info.isAlias) continue
            for (type in info.supportedTypes.filter { it == MediaFormat.MIMETYPE_VIDEO_HEVC || it == MediaFormat.MIMETYPE_VIDEO_AV1 }) {
                val c = info.getCapabilitiesForType(type)
                val v = c.videoCapabilities
                note("${info.name}: up to ${c.maxSupportedInstances} at once, width ${v.supportedWidths}, height ${v.supportedHeights}, low latency ${c.isFeatureSupported("low-latency")}")
            }
        }
    }

    private fun runTest(surfaces: Array<Surface>) {
        val lines = ArrayDeque<String>()
        fun show(s: String) {
            note(s)
            s.lines().forEach { lines.addLast(it) }
            while (lines.size > 17) lines.removeFirst()
            draw(surfaces[panel], lines)
        }
        val clips = layout.take(panel).map { "code_${it.pxW}x${it.pxH}.h265" }.distinct().associateWith { assets.open(it).use { s -> s.readBytes() } }
        val decoders = ArrayList<ClipDecoder>()
        fun visible(n: Int) = nativeSetVisible(((1 shl n) - 1) or (1 shl panel))
        fun measure(label: String, seconds: Int) {
            decoders.forEach { it.take() }
            var worn = true
            repeat(seconds * 4) { Thread.sleep(250); worn = worn && nativeIsFocused() }
            val r = decoders.map { it.take() }
            show(label + (if (worn) "" else " (headset was off, ignore)") + "\n" + String.format(Locale.US,
                "  slowest %.0f fps, decode p50 %.1f / worst p95 %.1f ms, late %d, %s",
                r.minOf { it.fps }, Stats.percentile(r.map { it.p50 }.sorted(), 0.5), r.maxOf { it.p95 }, r.sumOf { it.late }, heat()))
            r.mapNotNull { it.error }.distinct().forEach { show("  DECODER ERROR: $it") }
        }
        try {
            visible(0)
            show("QuestMac probe. Each step takes 8 seconds.")
            while (alive && !nativeIsFocused()) Thread.sleep(100)
            for (n in 1..panel) {
                val p = layout[n - 1]
                try {
                    decoders += ClipDecoder(clips.getValue("code_${p.pxW}x${p.pxH}.h265"), p.pxW, p.pxH, surfaces[n - 1])
                } catch (e: Exception) { show("Monitor $n refused: ${e.message}"); break }
                visible(n)
                Thread.sleep(500)
                measure("$n monitor(s) at 60 fps", 8)
            }
            visible(minOf(3, decoders.size))
            while (decoders.size > 3) decoders.removeAt(decoders.lastIndex).stop()
            show("Endurance: 3 monitors. Leave it on for up to 30 minutes, then quit.")
            var seconds = 0
            while (alive) { measure(String.format(Locale.US, "%d:%02d", seconds / 60, seconds % 60), 30); seconds += 30 }
        } finally {
            decoders.forEach { it.stop() }
        }
    }

    private fun heat(): String {
        val pm = getSystemService(PowerManager::class.java)
        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val temp = (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        return "heat ${pm.currentThermalStatus}/6, battery $level% $temp C"
    }

    private fun draw(surface: Surface, lines: Collection<String>) {
        val canvas = surface.lockCanvas(null)
        try {
            canvas.drawColor(Color.rgb(28, 30, 36))
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 24f; typeface = Typeface.MONOSPACE }
            lines.forEachIndexed { i, s -> canvas.drawText(s, 24f, 44f + i * 33, paint) }
        } finally { surface.unlockCanvasAndPost(canvas) }
    }

    @Synchronized private fun note(text: String) {
        Log.i("QuestMac", text)
        report.appendText(text + "\n")
    }
}
