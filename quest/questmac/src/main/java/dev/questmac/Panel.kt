package dev.questmac

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint

/** What the panel shows. Drawn again only when this or the hovered button changes. */
data class PanelContent(val title: String, val body: String, val big: String? = null, val buttons: List<Button> = emptyList()) {
    class Button(val label: String, val primary: Boolean = false, val action: () -> Unit) {
        // Actions are new objects each frame; only looks decide whether to redraw.
        override fun equals(other: Any?) = other is Button && label == other.label && primary == other.primary
        override fun hashCode() = label.hashCode()
    }
}

/** A translucent glass card with buttons. */
class Panel {
    companion object {
        const val WIDTH = 960
        const val HEIGHT = 760
        private const val PAD = 56f
        private const val BUTTON = 76f

        fun dot(size: Int, fill: Int, ring: Int): Bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also {
            val c = size / 2f
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }
            Canvas(it).run { drawCircle(c, c, c * 0.72f, p); p.style = Paint.Style.STROKE; p.strokeWidth = c * 0.14f; p.color = ring; drawCircle(c, c, c * 0.78f, p) }
        }
    }

    val bitmap: Bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f }
    private var drawn: Pair<PanelContent, Int>? = null
    private var spots: List<RectF> = emptyList()

    fun buttonAt(u: Float, v: Float): Int = spots.indexOfFirst { it.contains(u * WIDTH, v * HEIGHT) }

    /** Returns true if the picture changed. */
    fun draw(content: PanelContent, hovered: Int): Boolean {
        if (drawn == content to hovered) return false
        drawn = content to hovered
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val card = RectF(3f, 3f, WIDTH - 3f, HEIGHT - 3f)
        fill.color = Color.argb(205, 44, 46, 52)
        canvas.drawRoundRect(card, 44f, 44f, fill)
        stroke.color = Color.argb(110, 255, 255, 255)
        canvas.drawRoundRect(card, 44f, 44f, stroke)

        var y = PAD
        y += text(content.title, 42f, Typeface.create("sans-serif-medium", Typeface.NORMAL), Color.WHITE, y, 1) + 18
        content.big?.let { y += text(it, 104f, Typeface.create("sans-serif-medium", Typeface.NORMAL), Color.WHITE, y, 1) + 12 }
        val top = HEIGHT - PAD + 12 - content.buttons.size * (BUTTON + 14)
        if (content.body.isNotEmpty()) text(content.body, 29f, Typeface.SANS_SERIF, Color.argb(215, 255, 255, 255), y, maxOf(1, ((top - y) / 40).toInt()))

        spots = content.buttons.indices.map { i -> (top + i * (BUTTON + 14)).let { RectF(PAD, it, WIDTH - PAD, it + BUTTON) } }
        content.buttons.forEachIndexed { i, b ->
            fill.color = when {
                b.primary -> if (i == hovered) Color.rgb(64, 146, 255) else Color.rgb(20, 110, 235)
                else -> Color.argb(if (i == hovered) 95 else 45, 255, 255, 255)
            }
            canvas.drawRoundRect(spots[i], BUTTON / 2, BUTTON / 2, fill)
            val p = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 31f; color = Color.WHITE; textAlign = Paint.Align.CENTER; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
            val label = android.text.TextUtils.ellipsize(b.label, p, spots[i].width() - 60, android.text.TextUtils.TruncateAt.END).toString()
            canvas.drawText(label, spots[i].centerX(), spots[i].centerY() - (p.ascent() + p.descent()) / 2, p)
        }
        return true
    }

    private fun text(s: String, size: Float, face: Typeface, color: Int, y: Float, lines: Int): Int {
        val p = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size; typeface = face; this.color = color }
        val l = StaticLayout.Builder.obtain(s, 0, s.length, p, (WIDTH - 2 * PAD).toInt()).setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(4f, 1f).setMaxLines(lines).setEllipsize(android.text.TextUtils.TruncateAt.END).build()
        canvas.save(); canvas.translate(PAD, y); l.draw(canvas); canvas.restore()
        return l.height
    }
}
