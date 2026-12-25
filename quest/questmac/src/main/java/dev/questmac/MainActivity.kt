package dev.questmac

import android.app.Activity
import android.net.wifi.WifiManager
import android.os.Bundle
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import dev.questmac.core.MacKeys

class MainActivity : Activity() {
    private lateinit var workspace: Workspace
    private lateinit var host: XrHost
    private lateinit var discovery: Discovery
    private lateinit var wifi: WifiManager.WifiLock

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        workspace = Workspace(MacStore(this), intent.getStringExtra("host")) { host }
        host = XrHost(this, object : XrHost.Events by workspace {
            override fun onEnded(error: String?) {
                runOnUiThread {
                    if (error != null) { Log.e("QuestMac", error); Toast.makeText(this@MainActivity, error, Toast.LENGTH_LONG).show() }
                    finish()
                }
            }
        })
        // Stops Wi-Fi power saving from adding delay while the app is in use.
        wifi = getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "questmac")
        discovery = Discovery(this) { workspace.found(it) }
        setContentView(MouseView())
        host.start()
    }

    override fun onStart() { super.onStart(); wifi.acquire(); workspace.resume(); discovery.start() }
    override fun onStop() { wifi.release(); discovery.stop(); workspace.pause(); super.onStop() }
    override fun onDestroy() { host.stop(); super.onDestroy() }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val keyboard = e.device?.let { it.supportsSource(InputDevice.SOURCE_KEYBOARD) && it.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC } ?: false
        val code = MacKeys.fromAndroid(e.keyCode)
        if (!keyboard || code == null || !workspace.takesKeys) return super.dispatchKeyEvent(e)
        when (e.action) {
            KeyEvent.ACTION_DOWN -> workspace.key(code, if (e.repeatCount > 0) 2 else 1)
            KeyEvent.ACTION_UP -> workspace.key(code, 0)
        }
        return true
    }

    /** Captures a mouse paired to the headset, so it moves the Mac's cursor instead of Android's. */
    private inner class MouseView : View(this) {
        init { isFocusable = true; isFocusableInTouchMode = true; requestFocus() }

        override fun onWindowFocusChanged(focused: Boolean) {
            super.onWindowFocusChanged(focused)
            if (focused) { requestFocus(); requestPointerCapture() } else workspace.releaseKeys()
        }

        override fun onCapturedPointerEvent(e: MotionEvent): Boolean {
            if (!e.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)) return false
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_HOVER_MOVE -> {
                    var x = e.x
                    var y = e.y
                    for (i in 0 until e.historySize) { x += e.getHistoricalX(i); y += e.getHistoricalY(i) }
                    workspace.mouseMove(x, y)
                }
                MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                    val b = when (e.actionButton) { MotionEvent.BUTTON_PRIMARY -> 0; MotionEvent.BUTTON_SECONDARY -> 1; MotionEvent.BUTTON_TERTIARY -> 2; else -> return true }
                    workspace.mouseButton(b, e.actionMasked == MotionEvent.ACTION_BUTTON_PRESS)
                }
                MotionEvent.ACTION_SCROLL -> workspace.mouseScroll(-e.getAxisValue(MotionEvent.AXIS_HSCROLL) * 40, e.getAxisValue(MotionEvent.AXIS_VSCROLL) * 40)
            }
            return true
        }
    }
}
