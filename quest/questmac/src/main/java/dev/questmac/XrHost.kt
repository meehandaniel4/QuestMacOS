package dev.questmac

import android.app.Activity
import android.graphics.Bitmap
import android.view.Surface
import dev.questmac.core.Hand
import dev.questmac.core.Pose
import dev.questmac.core.Quad
import dev.questmac.core.Quat
import dev.questmac.core.Vec3
import java.nio.ByteBuffer

/** What the headset reported for one frame. */
class XrFrame(val dt: Float, val head: Pose?, val hands: List<Hand>, val menu: Boolean)

/** Kotlin side of xr_host.cpp. All callbacks arrive on the XR thread. */
class XrHost(private val activity: Activity, private val events: Events) {
    interface Events {
        fun onReady()
        fun onFrame(frame: XrFrame)
        fun onFocus(focused: Boolean)
        fun onSurface(id: Int, surface: Surface)
        /** Must not return until nothing writes to any surface. */
        fun onSurfacesLost()
        fun onEnded(error: String?)
        fun onNote(text: String)
    }

    fun start() = nativeStart(activity)
    fun stop() = nativeStop()
    fun createSurface(id: Int, width: Int, height: Int) = nativeCreateSurface(id, width, height)

    fun upload(id: Int, bitmap: Bitmap) {
        val b = ByteBuffer.allocateDirect(bitmap.width * bitmap.height * 4)
        bitmap.copyPixelsToBuffer(b)
        nativeUpload(id, bitmap.width, bitmap.height, b)
    }

    /** Null hides the layer. Higher order draws on top. */
    fun place(id: Int, quad: Quad?, order: Int = 0) {
        val q = quad ?: Quad(Pose(Vec3(0f, 0f, 0f)), 1f, 1f)
        val p = q.pose.position
        val r = q.pose.rotation
        nativePlace(id, quad != null, order, p.x, p.y, p.z, r.x, r.y, r.z, r.w, q.width, q.height)
    }

    @Suppress("unused") private fun onReady() = events.onReady()
    @Suppress("unused") private fun onFocus(focused: Boolean) = events.onFocus(focused)
    @Suppress("unused") private fun onSurface(id: Int, surface: Surface) = events.onSurface(id, surface)
    @Suppress("unused") private fun onSurfacesLost() = events.onSurfacesLost()
    @Suppress("unused") private fun onEnded(error: String?) = events.onEnded(error)
    @Suppress("unused") private fun onNote(text: String) = events.onNote(text)

    @Suppress("unused") private fun onFrame(f: FloatArray) {
        fun pose(i: Int) = Pose(Vec3(f[i], f[i + 1], f[i + 2]), Quat(f[i + 3], f[i + 4], f[i + 5], f[i + 6]))
        val hands = List(2) { h ->
            val i = 9 + h * 14
            if (f[i] == 0f) Hand.absent
            else Hand(f[i].toInt(), pose(i + 1), f[i + 8] > 0, f[i + 9] > 0, f[i + 10] > 0, f[i + 11], f[i + 12])
        }
        events.onFrame(XrFrame(f[0], if (f[8] > 0) pose(1) else null, hands, f[9 + 13] > 0 || f[9 + 27] > 0))
    }

    private external fun nativeStart(activity: Activity)
    private external fun nativeStop()
    private external fun nativeCreateSurface(id: Int, width: Int, height: Int)
    private external fun nativeUpload(id: Int, width: Int, height: Int, pixels: ByteBuffer)
    private external fun nativePlace(id: Int, visible: Boolean, order: Int, x: Float, y: Float, z: Float, qx: Float, qy: Float, qz: Float, qw: Float, width: Float, height: Float)

    companion object { init { System.loadLibrary("questmac") } }
}
