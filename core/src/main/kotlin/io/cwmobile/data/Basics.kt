package io.cwmobile.data

import io.cwmobile.script.Block
import io.cwmobile.script.Node
import io.cwmobile.script.Scalar

/** In-game date such as `1936.1.1` or `1936.1.1.12` (with hour). Comparable. */
data class GameDate(val year: Int, val month: Int, val day: Int, val hour: Int = 0) : Comparable<GameDate> {
    override fun compareTo(other: GameDate): Int =
        compareValuesBy(this, other, { it.year }, { it.month }, { it.day }, { it.hour })

    override fun toString(): String = "$year.$month.$day" + if (hour != 0) ".$hour" else ""

    companion object {
        val START_1936 = GameDate(1936, 1, 1, 12)

        /** Parse `Y.M.D[.H]`; null when [s] is not a date. */
        fun parse(s: String?): GameDate? {
            if (s == null || s.isEmpty() || !s[0].isDigit()) return null
            val parts = s.split('.')
            if (parts.size < 3 || parts.size > 4) return null
            val n = parts.map { it.toIntOrNull() ?: return null }
            return GameDate(n[0], n[1], n[2], n.getOrElse(3) { 0 })
        }
    }
}

/** Simple 8-bit RGB colour, independent of LibGDX so loaders stay testable. */
data class Rgb(val r: Int, val g: Int, val b: Int) {
    val packed: Int get() = (r shl 16) or (g shl 8) or b

    companion object {
        /** Read `{ r g b }`, `rgb { r g b }`, `HSV { h s v }` (0..1) or `hsv360 { h s v }`. */
        fun fromBlock(b: Block?): Rgb? {
            if (b == null) return null
            val v = b.numberItems()
            if (v.size < 3) return null
            return when (b.tag?.lowercase()) {
                "hsv" -> hsv(v[0], v[1], v[2])
                "hsv360" -> hsv(v[0] / 360.0, v[1] / 100.0, v[2] / 100.0)
                else -> {
                    // plain triples are 0..255, though a few use 0..1 floats
                    val scale = if (v.all { it <= 1.0 } && b.items().any { '.' in it }) 255.0 else 1.0
                    Rgb((v[0] * scale).toInt().coerceIn(0, 255), (v[1] * scale).toInt().coerceIn(0, 255), (v[2] * scale).toInt().coerceIn(0, 255))
                }
            }
        }

        fun hsv(h: Double, s: Double, v: Double): Rgb {
            val hh = ((h % 1.0) + 1.0) % 1.0 * 6.0
            val i = hh.toInt()
            val f = hh - i
            val p = v * (1 - s)
            val q = v * (1 - s * f)
            val t = v * (1 - s * (1 - f))
            val (r, g, bl) = when (i) {
                0 -> Triple(v, t, p)
                1 -> Triple(q, v, p)
                2 -> Triple(p, v, t)
                3 -> Triple(p, q, v)
                4 -> Triple(t, p, v)
                else -> Triple(v, p, q)
            }
            return Rgb((r * 255).toInt().coerceIn(0, 255), (g * 255).toInt().coerceIn(0, 255), (bl * 255).toInt().coerceIn(0, 255))
        }
    }
}

internal fun Block.dated(): List<Pair<GameDate, Block>> =
    entries.mapNotNull { n: Node ->
        val d = GameDate.parse(n.key)
        val b = n.value as? Block
        if (d != null && b != null) d to b else null
    }.sortedBy { it.first }

internal fun scalarText(n: Node): String? = (n.value as? Scalar)?.text
