package dev.questmac.probe

/** Splits an Annex B HEVC stream with access unit delimiters into frames. */
object AnnexB {
    private const val AUD = 35

    data class Unit(val offset: Int, val size: Int)

    fun accessUnits(data: ByteArray): List<Unit> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 3 < data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                val type = (data[i + 3].toInt() shr 1) and 0x3F
                if (type == AUD) starts += if (i > 0 && data[i - 1].toInt() == 0) i - 1 else i
                i += 3
            } else i++
        }
        return starts.mapIndexed { n, s -> Unit(s, (starts.getOrNull(n + 1) ?: data.size) - s) }
    }
}

object Stats {
    fun percentile(sorted: List<Double>, p: Double): Double =
        if (sorted.isEmpty()) Double.NaN else sorted[minOf(sorted.size - 1, (sorted.size * p).toInt())]
}
