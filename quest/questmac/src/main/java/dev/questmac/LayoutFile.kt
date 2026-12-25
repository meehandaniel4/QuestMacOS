package dev.questmac

import dev.questmac.core.Layout
import dev.questmac.core.Problem
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Remembers the arrangement on screen, so it is back after a restart. */
class LayoutFile(folder: File) {
    private val file = File(folder, "layouts.json")

    /** Null when nothing was saved or the file is damaged. */
    fun load(): Layout? {
        if (!file.exists()) return null
        return try {
            val list = JSONObject(file.readText()).getJSONArray("layouts")
            (0 until list.length()).map { list.getJSONObject(it).getJSONObject("layout") }.firstOrNull { it.optString("id") == CURRENT }?.let(Layout::parse)
        } catch (e: Exception) {
            QuestLog.write(Problem.LAYOUT_FILE.says("The saved monitor arrangement was damaged, starting over: ${e.message}"))
            file.renameTo(File(file.path + ".damaged"))
            null
        }
    }

    fun save(l: Layout) {
        try {
            val entry = JSONObject().put("t", System.currentTimeMillis()).put("deleted", false).put("layout", l.json())
            val new = File(file.path + ".new")
            new.writeText(JSONObject().put("v", 1).put("current", CURRENT).put("layouts", JSONArray().put(entry)).toString())
            if (!new.renameTo(file)) throw java.io.IOException("rename failed")
        } catch (e: Exception) { QuestLog.write(Problem.LAYOUT_FILE.says("Couldn't save the monitor arrangement: ${e.message}")) }
    }

    companion object { const val CURRENT = "current" }
}
