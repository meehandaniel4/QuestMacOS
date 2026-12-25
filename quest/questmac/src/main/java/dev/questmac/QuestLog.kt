package dev.questmac

import android.util.Log
import dev.questmac.core.Msg
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The headset's log. It is a plain text file that a computer can copy over USB, and while a Mac is
 * connected every line also goes there. Never log keys, codes, typed keys or screen content.
 */
object QuestLog {
    private const val LIMIT = 1 shl 20
    /** How much of the past a Mac gets when it connects. */
    private const val PAST = 256 * 1024
    private const val PART = 32 * 1024
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "questlog").apply { isDaemon = true } }
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    // Only touched on the worker.
    private var file: File? = null
    private var older: File? = null
    private var send: ((ByteArray) -> Unit)? = null

    fun open(folder: File) = worker.execute {
        folder.mkdirs()
        file = File(folder, "headset.log")
        older = File(folder, "headset-older.log")
    }

    fun write(text: String) {
        Log.i("QuestMac", text)
        val now = Date()
        worker.execute {
            val line = "${stamp.format(now)} $text\n".toByteArray()
            append(line)
            send?.invoke(Msg.log(false, line))
        }
    }

    /** Before the app dies: returns once the text is on disk, or after a second. */
    fun writeNow(text: String) {
        write(text)
        runCatching { worker.submit {}.get(1, java.util.concurrent.TimeUnit.SECONDS) }
    }

    /** Sends the recent past, then every new line, until [detach]. */
    fun attach(to: (ByteArray) -> Unit) = worker.execute {
        val all = listOfNotNull(older, file).map { f -> runCatching { f.readBytes() }.getOrDefault(ByteArray(0)) }.fold(ByteArray(0)) { a, b -> a + b }
        val past = all.copyOfRange(maxOf(0, all.size - PAST), all.size)
        var at = 0
        do {
            val end = minOf(past.size, at + PART)
            to(Msg.log(at == 0, past.copyOfRange(at, end)))
            at = end
        } while (at < past.size)
        send = to
    }

    fun detach() = worker.execute { send = null }

    private fun append(line: ByteArray) {
        val f = file ?: return
        // A full disk must not stop the app.
        runCatching {
            if (f.length() > LIMIT) { older?.delete(); older?.let(f::renameTo) }
            FileOutputStream(f, true).use { it.write(line) }
        }
    }
}
