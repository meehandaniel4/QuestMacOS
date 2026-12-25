package dev.questmac.core

import org.json.JSONObject

/** One virtual monitor as the Mac reports it. [state] is starting, on, adjusted or failed. */
data class MonitorState(val id: Int, val state: String, val points: Points, val text: String)

/** What the Mac made of the wanted monitors (message 51). Parsing throws on damaged data; the caller drops the message. */
data class MacMonitors(
    val rev: Int, val max: Int, val why: String, val monitors: List<MonitorState>,
    val mainAvailable: Boolean, val mainOn: Boolean, val mainPoints: Points?, val mainText: String,
) {
    companion object {
        fun parse(j: JSONObject): MacMonitors {
            val list = j.getJSONArray("monitors")
            val main = j.optJSONObject("main")
            return MacMonitors(
                j.getInt("rev"), j.optInt("max", 0), j.optString("why"),
                (0 until list.length()).map { list.getJSONObject(it) }
                    .map { m -> MonitorState(m.getInt("id"), m.optString("state", "starting"), points(m), m.optString("text")) }
                    .filter { it.id in 0..MonitorSpec.MAX_ID },
                main?.optBoolean("available") ?: false, main?.optBoolean("on") ?: false,
                main?.takeIf { it.has("w") && it.has("h") }?.let(::points), main?.optString("text") ?: "",
            )
        }

        private fun points(j: JSONObject): Points {
            val w = j.getInt("w")
            val h = j.getInt("h")
            require(w > 0 && h > 0) { "Bad size" }
            return Points.fit(w.toFloat(), h.toFloat())
        }
    }
}

/** The Mac's battery, power, lid and permissions (message 65). Missing fields take the defaults; numbers are clamped. */
data class MacStatus(
    val battery: Float?, val charging: Boolean, val power: Boolean, val lidClosed: Boolean, val thermal: Int,
    val canSee: Boolean, val canControl: Boolean, val locked: Boolean,
) {
    companion object {
        fun parse(j: JSONObject) = MacStatus(
            battery = j.optDouble("battery").takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 1f),
            charging = j.optBoolean("charging"), power = j.optBoolean("power"), lidClosed = j.optBoolean("lidClosed"),
            thermal = j.optInt("thermal", 0).coerceIn(0, 3), canSee = j.optBoolean("canSee"), canControl = j.optBoolean("canControl"),
            locked = j.optBoolean("locked"),
        )
    }
}
