package dev.questmac

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import dev.questmac.core.Chrome
import dev.questmac.core.Region
import kotlin.math.roundToInt

/** What can be pointed at around a monitor. */
sealed interface Spot {
    data object MainScreen : Spot
    data object Add : Spot
    data class Part(val region: Region) : Spot
}

/** The two pills above the main monitor. */
data class Pills(val main: Boolean, val canAdd: Boolean)

/** The text on a monitor without a picture. With no words it is only a dark background. */
data class Card(val title: String, val text: String)

/** Everything a frame's looks depend on, in meters. [chrome] is null for pills floating alone. */
data class FrameLook(val chrome: Chrome?, val pills: Pills?, val card: Card?, val hover: Spot?) {
    private val above get() = if (pills != null) PILLS else 0f
    val width get() = maxOf(chrome?.outerWidth ?: 0f, if (pills != null) PILLS_WIDTH else 0f)
    val height get() = (chrome?.outerHeight ?: 0f) + above
    /** How far the picture's middle sits above the monitor's. */
    val rise get() = above / 2 - (chrome?.drop ?: 0f)

    fun spot(u: Float, v: Float): Spot? {
        val x = (u - 0.5f) * width
        val y = v * height
        if (y < above) return when {
            y !in PILL_TOP..PILL_TOP + PILL -> null
            x in MAIN_X..MAIN_X + MAIN_WIDTH -> Spot.MainScreen
            x in ADD_X..ADD_X + ADD_WIDTH -> Spot.Add
            else -> null
        }
        val c = chrome ?: return null
        return c.region(x / c.outerWidth + 0.5f, (y - above) / c.outerHeight)?.let { Spot.Part(it) }
    }

    companion object {
        const val PILLS = 0.09f
        const val PILL = 0.046f
        const val PILL_TOP = 0.022f
        const val MAIN_WIDTH = 0.25f
        const val ADD_WIDTH = 0.18f
        const val PILLS_WIDTH = 0.48f
        const val MAIN_X = -(MAIN_WIDTH + 0.02f + ADD_WIDTH) / 2
        const val ADD_X = MAIN_X + MAIN_WIDTH + 0.02f
    }
}

/** Draws the glass around one monitor. Not used from more than one thread. */
class FrameView {
    lateinit var bitmap: Bitmap; private set
    private var drawn: FrameLook? = null
    private var drawnAt = 0L
    private lateinit var canvas: Canvas
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    /** Returns true if the picture changed. While [resizing] the bitmap keeps its size and changes at most 20 times a second. */
    fun draw(look: FrameLook, resizing: Boolean, now: Long): Boolean {
        if (look == drawn || (resizing && drawn != null && now - drawnAt < 50)) return false
        if (drawn == null || !resizing) {
            val k = minOf(DENSITY, LONGEST / maxOf(look.width, look.height))
            val w = (look.width * k).roundToInt().coerceAtLeast(16)
            val h = (look.height * k).roundToInt().coerceAtLeast(16)
            if (drawn == null || bitmap.width != w || bitmap.height != h) { bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); canvas = Canvas(bitmap) }
        }
        drawn = look
        drawnAt = now
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        canvas.save()
        // From here on in millimeters, with 0, 0 in the middle of the top edge.
        canvas.scale(bitmap.width / mm(look.width), bitmap.height / mm(look.height))
        canvas.translate(mm(look.width) / 2, 0f)
        look.pills?.let { pills(it, look.hover) }
        look.chrome?.let { c ->
            canvas.translate(0f, mm(look.height / 2 + look.rise))
            frame(c, look.card, (look.hover as? Spot.Part)?.region)
        }
        canvas.restore()
        return true
    }

    /** 0, 0 is the middle of the monitor and y points down. */
    private fun frame(c: Chrome, card: Card?, hover: Region?) {
        val w = mm(c.width) / 2
        val h = mm(c.height) / 2
        val b = mm(c.border)
        val outer = RectF(-w - b, -h - b, w + b, h + b)
        val glass = Path().apply {
            fillType = Path.FillType.EVEN_ODD
            addRoundRect(outer, 24f, 24f, Path.Direction.CW)
            addRect(-w, -h, w, h, Path.Direction.CW)
        }
        fill.color = Color.argb(70, 255, 255, 255)
        canvas.drawPath(glass, fill)
        line.color = Color.argb(120, 255, 255, 255); line.strokeWidth = 1.6f
        canvas.drawRoundRect(outer, 24f, 24f, line)

        if (card != null) {
            fill.color = Color.argb(215, 26, 28, 33)
            canvas.drawRect(-w, -h, w, h, fill)
            if (card.title.isNotEmpty()) {
                val size = (h * 0.16f).coerceIn(10f, 34f)
                text(card.title, size, 0f, -size * 1.6f, w * 1.8f, 1, Color.WHITE)
                text(card.text, size * 0.62f, 0f, size * 0.1f, w * 1.8f, 4, Color.argb(200, 255, 255, 255))
            }
        }
        if (hover is Region.Edge) {
            val (x, y) = hover.handle
            line.color = Color.argb(240, 255, 255, 255); line.strokeWidth = 5f; line.strokeCap = Paint.Cap.ROUND
            val ox = w + b
            val oy = h + b
            if (hover.handle.isCorner) {
                val s = 26f
                canvas.drawArc(RectF(x * ox - s - x * s, y * oy - s - y * s, x * ox + s - x * s, y * oy + s - y * s), if (x < 0 && y < 0) 180f else if (y < 0) 270f else if (x > 0) 0f else 90f, 90f, false, line)
            } else if (x != 0) canvas.drawLine(x * ox, -minOf(60f, h / 2), x * ox, minOf(60f, h / 2), line)
            else canvas.drawLine(-minOf(60f, w / 2), y * oy, minOf(60f, w / 2), y * oy, line)
        }
        val y = -mm(c.barY)
        fill.color = Color.argb(if (hover == Region.Dot) 255 else 170, 255, 255, 255)
        canvas.drawCircle(mm(c.dotX), y, if (hover == Region.Dot) 9f else 7f, fill)
        fill.color = Color.argb(if (hover == Region.Bar) 255 else 170, 255, 255, 255)
        val t = if (hover == Region.Bar) 5f else 3.8f
        canvas.drawRoundRect(RectF(mm(c.barX - c.barWidth / 2), y - t, mm(c.barX + c.barWidth / 2), y + t), t, t, fill)
    }

    private fun pills(p: Pills, hover: Spot?) {
        fun pill(x: Float, width: Float, hot: Boolean): RectF {
            val r = RectF(mm(x), mm(FrameLook.PILL_TOP), mm(x + width), mm(FrameLook.PILL_TOP + FrameLook.PILL))
            fill.color = if (hot) Color.argb(225, 84, 88, 98) else Color.argb(190, 48, 50, 57)
            canvas.drawRoundRect(r, r.height() / 2, r.height() / 2, fill)
            line.color = Color.argb(110, 255, 255, 255); line.strokeWidth = 1.4f
            canvas.drawRoundRect(r, r.height() / 2, r.height() / 2, line)
            return r
        }
        val a = pill(FrameLook.MAIN_X, FrameLook.MAIN_WIDTH, hover == Spot.MainScreen)
        text(if (p.main) "Main Screen: On" else "Main Screen: Off", 19f, a.left + 98f, a.centerY() - 11f, 170f, 1, Color.WHITE)
        val s = RectF(a.right - 58f, a.centerY() - 12f, a.right - 14f, a.centerY() + 12f)
        fill.color = if (p.main) Color.rgb(52, 199, 89) else Color.argb(110, 255, 255, 255)
        canvas.drawRoundRect(s, 12f, 12f, fill)
        fill.color = Color.WHITE
        canvas.drawCircle(if (p.main) s.right - 12f else s.left + 12f, s.centerY(), 9.5f, fill)

        val b = pill(FrameLook.ADD_X, FrameLook.ADD_WIDTH, hover == Spot.Add && p.canAdd)
        text("+ Add Monitor", 19f, b.centerX(), b.centerY() - 11f, 165f, 1, Color.argb(if (p.canAdd) 255 else 95, 255, 255, 255))
    }

    /** Centered on x, starting at y. */
    private fun text(s: String, size: Float, x: Float, y: Float, width: Float, lines: Int, color: Int) = drawText(canvas, s, size, x, y, width, lines, color)

    companion object {
        /** Pixels per meter, and the longest side in pixels. */
        private const val DENSITY = 1000f
        private const val LONGEST = 1400f
        private fun mm(m: Float) = m * 1000

        private fun drawText(c: Canvas, s: String, size: Float, x: Float, y: Float, width: Float, lines: Int, color: Int): Int {
            val p = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply { textSize = size; this.color = color; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
            val l = StaticLayout.Builder.obtain(s, 0, s.length, p, width.roundToInt().coerceAtLeast(1)).setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setMaxLines(lines).setEllipsize(TextUtils.TruncateAt.END).setIncludePad(false).build()
            c.save(); c.translate(x - width / 2, y); l.draw(c); c.restore()
            return l.height
        }

        const val TOAST_WIDTH = 0.62f
        const val TOAST_HEIGHT = 0.11f

        fun toast(text: String): Bitmap = Bitmap.createBitmap(992, 176, Bitmap.Config.ARGB_8888).also {
            val c = Canvas(it)
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(225, 40, 42, 48) }
            c.drawRoundRect(RectF(2f, 2f, 990f, 174f), 44f, 44f, p)
            p.style = Paint.Style.STROKE; p.strokeWidth = 2f; p.color = Color.argb(110, 255, 255, 255)
            c.drawRoundRect(RectF(2f, 2f, 990f, 174f), 44f, 44f, p)
            drawText(c, text, 33f, 496f, 26f, 900f, 3, Color.WHITE)
        }
    }
}
