package dev.questmac

import android.app.Activity
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import dev.questmac.core.MacKeys
import dev.questmac.core.Problem
import java.io.File

class MainActivity : Activity() {
    private lateinit var workspace: Workspace
    private lateinit var host: XrHost
    private lateinit var discovery: Discovery
    private lateinit var wifi: WifiManager.WifiLock

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        startLog()
        workspace = Workspace(MacStore(this), LayoutFile(filesDir), intent.getStringExtra("host"), ::health) { host }
        host = XrHost(this, object : XrHost.Events by workspace {
            override fun onEnded(error: String?) {
                runOnUiThread {
                    if (error != null) { QuestLog.write(Problem.HEADSET_DISPLAY.says(error)); Toast.makeText(this@MainActivity, Problem.HEADSET_DISPLAY.says(error), Toast.LENGTH_LONG).show() }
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

    /** Android/data/dev.questmac/files/logs, where a computer can copy it over USB. */
    private fun startLog() {
        QuestLog.open(File(getExternalFilesDir(null) ?: filesDir, "logs"))
        val app = packageManager.getPackageInfo(packageName, 0)
        QuestLog.write("QuestMac ${app.versionName} on ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, build ${Build.DISPLAY}")
        // How the last run ended. This also catches crashes in native code, which no handler sees.
        getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(packageName, 0, 1).firstOrNull()?.let { e ->
            val crashed = e.reason in listOf(ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_LOW_MEMORY)
            val text = "The last run ended at ${java.util.Date(e.timestamp)}, reason ${e.reason}, status ${e.status}, ${e.pss / 1024} MB: ${e.description ?: "no details"}"
            QuestLog.write(if (crashed) Problem.CRASHED.says(text) else text)
        }
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            QuestLog.writeNow(Problem.CRASHED.says("Crashed on ${t.name}") + "\n" + Log.getStackTraceString(e))
            before?.uncaughtException(t, e)
        }
    }

    /** Battery and heat, for the log. */
    private fun health(): String {
        val battery = getSystemService(BatteryManager::class.java)
        return "battery ${battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)}%, charging ${battery.isCharging}, heat ${getSystemService(PowerManager::class.java).currentThermalStatus}"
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
