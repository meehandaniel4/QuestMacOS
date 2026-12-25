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

/** What the headset reported for one frame. [anchor] is the room's anchor, null until it can be located. */
class XrFrame(val dt: Float, val head: Pose?, val hands: List<Hand>, val menu: Boolean, val anchor: Pose? = null)

/** Kotlin side of xr_host.cpp. All callbacks arrive on the XR thread. */
class XrHost(private val activity: Activity, private val events: Events) {
    interface Events {
        fun onReady()
        fun onFrame(frame: XrFrame)
        fun onFocus(focused: Boolean)
        fun onSurface(id: Int, surface: Surface)
        /** The headset could not make a picture surface for this id. [why] is plain text. */
        fun onSurfaceFailed(id: Int, why: String) {}
        /** Must not return until nothing writes to any surface. */
        fun onSurfacesLost()
        fun onEnded(error: String?)
        fun onNote(text: String)
        /** Answers an anchor request: the uuid of the anchor, or null when it failed or was not found. */
        fun onAnchor(request: Int, uuid: String?) {}
        /** The headset recentered. Monitors follow the anchor, so nothing else needs to move. */
        fun onRecenter() {}
    }

    fun start() = nativeStart(activity)
    fun stop() = nativeStop()
    fun createSurface(id: Int, width: Int, height: Int) = nativeCreateSurface(id, width, height)

    /** Releases the layer for [id]. Stop anything that writes to a surface first. */
    fun destroy(id: Int) = nativeDestroy(id)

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

    /** Saves [pose], given in the room's world space, as the new anchor. Answered by onAnchor. */
    fun createAnchor(request: Int, pose: Pose) {
        val p = pose.position
        val r = pose.rotation
        nativeCreateAnchor(request, p.x, p.y, p.z, r.x, r.y, r.z, r.w)
    }

    /** Looks for the saved anchor with this uuid. Answered by onAnchor. */
    fun findAnchor(request: Int, uuid: String) = nativeFindAnchor(request, uuid)

    /** Forgets the saved anchor with this uuid. Nothing is answered. */
    fun eraseAnchor(uuid: String) = nativeEraseAnchor(uuid)

    @Suppress("unused") private fun onReady() = events.onReady()
    @Suppress("unused") private fun onFocus(focused: Boolean) = events.onFocus(focused)
    @Suppress("unused") private fun onSurface(id: Int, surface: Surface) = events.onSurface(id, surface)
    @Suppress("unused") private fun onSurfaceFailed(id: Int, why: String) = events.onSurfaceFailed(id, why)
    @Suppress("unused") private fun onSurfacesLost() = events.onSurfacesLost()
    @Suppress("unused") private fun onEnded(error: String?) = events.onEnded(error)
    @Suppress("unused") private fun onNote(text: String) = events.onNote(text)
    @Suppress("unused") private fun onAnchor(request: Int, uuid: String?) = events.onAnchor(request, uuid)
    @Suppress("unused") private fun onRecenter() = events.onRecenter()

    @Suppress("unused") private fun onFrame(f: FloatArray) {
        fun pose(i: Int) = Pose(Vec3(f[i], f[i + 1], f[i + 2]), Quat(f[i + 3], f[i + 4], f[i + 5], f[i + 6]))
        val hands = List(2) { h ->
            val i = 9 + h * 14
            if (f[i] == 0f) Hand.absent
            else Hand(f[i].toInt(), pose(i + 1), f[i + 8] > 0, f[i + 9] > 0, f[i + 10] > 0, f[i + 11], f[i + 12])
        }
        // Anchor pose at 37 and its valid flag at 44, after both hands (see kAnchorAt in xr_host.cpp).
        val anchor = if (f[44] > 0) pose(37) else null
        events.onFrame(XrFrame(f[0], if (f[8] > 0) pose(1) else null, hands, f[9 + 13] > 0 || f[9 + 27] > 0, anchor))
    }

    private external fun nativeStart(activity: Activity)
    private external fun nativeStop()
    private external fun nativeCreateSurface(id: Int, width: Int, height: Int)
    private external fun nativeDestroy(id: Int)
    private external fun nativeUpload(id: Int, width: Int, height: Int, pixels: ByteBuffer)
    private external fun nativePlace(id: Int, visible: Boolean, order: Int, x: Float, y: Float, z: Float, qx: Float, qy: Float, qz: Float, qw: Float, width: Float, height: Float)
    private external fun nativeCreateAnchor(request: Int, x: Float, y: Float, z: Float, qx: Float, qy: Float, qz: Float, qw: Float)
    private external fun nativeFindAnchor(request: Int, uuid: String)
    private external fun nativeEraseAnchor(uuid: String)

    companion object { init { System.loadLibrary("questmac") } }
}
