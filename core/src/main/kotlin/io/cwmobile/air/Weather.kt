package io.cwmobile.air

import io.cwmobile.data.DataRoot
import io.cwmobile.script.Block
import java.time.LocalDate

/** The precipitation of a region on a day. */
enum class Phenomenon(val label: String, val modifier: String?, val icon: Int) {
    CLEAR("Clear", null, 0), RAIN_LIGHT("Light rain", "weather_rain_light", 1), RAIN_HEAVY("Heavy rain", "weather_rain_heavy", 2),
    SNOW("Snow", "weather_snow", 3), BLIZZARD("Blizzard", "weather_blizzard", 4), SANDSTORM("Sandstorm", "weather_sandstorm", 5),
}

/** What the weather of one strategic region is on one day. [mud]: wet ground; [cold]/[heat] 0 none, 1 very, 2 extreme. */
class RegionWeather(val region: Int, val phenomenon: Phenomenon, val temperature: Double, val mud: Boolean, val cold: Int, val heat: Int) {
    val label: String get() = phenomenon.label + (if (mud) ", mud" else "") + (if (cold == 2) ", extreme cold" else if (cold == 1) ", very cold" else "") +
        (if (heat == 2) ", extreme heat" else if (heat == 1) ", very hot" else "")
}

/** One `period` of a strategic region's `weather` block: the dates (month, day, both counted from 0), the temperature range and the weights. */
class WeatherPeriod(val fromMonth: Int, val fromDay: Int, val toMonth: Int, val toDay: Int, val tMin: Double, val tMax: Double, val weights: Map<Phenomenon, Double>, val mud: Double, val arctic: Double) {
    fun covers(month0: Int, day0: Int): Boolean {
        val a = fromMonth * 32 + fromDay; val b = toMonth * 32 + toDay; val c = month0 * 32 + day0
        return c in a..b
    }
}

/** A place on the map where the game draws weather effects (`map/weatherpositions.txt`): region, map x, map y from the top (the file counts z from the bottom). */
class WeatherSpot(val region: Int, val x: Float, val y: Float, val big: Boolean)

/**
 * Weather basics from the user's own data: the `weather` periods of every strategic region (`map/strategicregions`: date range, temperature range, relative
 * weights of no phenomenon / light rain / heavy rain / snow / blizzard / sandstorm, mud), the static modifiers of the weather states
 * (`common/modifiers/00_static_modifiers.txt`: `weather_rain_light`... with `air_mission_efficiency`, `air_accidents`, `air_detection`, `naval_strike`...)
 * and the effect positions of `map/weatherpositions.txt`.
 *
 * SIMPLIFIED (not the PC weather simulation, which runs hourly with a moving front): a region keeps one weather per spell of [SPELL_DAYS] days (a hash of
 * region and spell number picks the phenomenon with the period's weights, so a date and a region always give the same weather and nothing needs saving);
 * the temperature is a hash-picked point of the period's range; mud needs warm wet ground (rain in the spell or a thaw) and happens with probability
 * `mud / (1 + mud)`; very cold / extreme cold / very hot / extreme hot use the engine thresholds [VERY_COLD], [EXTREME_COLD], [VERY_HOT], [EXTREME_HOT]
 * (the data names the states but gives no temperatures). Night, wind and ground snow depth are not modelled.
 */
class WeatherSystem(
    private val periods: Map<Int, List<WeatherPeriod>>,
    /** Static modifier name -> its numbers. */
    private val statics: Map<String, Map<String, Double>>,
    val spots: List<WeatherSpot> = emptyList(),
) {
    private val cache = HashMap<Long, RegionWeather>()
    val regions: Set<Int> get() = periods.keys

    fun has(region: Int) = periods.containsKey(region)

    private fun mix(a: Long, b: Long): Long {
        var h = a * -0x61c8864680b583ebL + b * 0x2545F4914F6CDD1DL
        h = h xor (h ushr 29); h *= -0x4b47d5d1a8e1b3d9L; h = h xor (h ushr 32)
        return h
    }
    private fun unit(h: Long): Double = ((h ushr 11) and 0xFFFFFFFFFFFFFL) / 4503599627370496.0

    fun weather(region: Int, epochDay: Long): RegionWeather {
        if (cache.size > 40000) cache.clear()
        return cache.getOrPut(epochDay * 4096L + region) { compute(region, epochDay) }
    }

    private fun compute(region: Int, epochDay: Long): RegionWeather {
        val list = periods[region] ?: return RegionWeather(region, Phenomenon.CLEAR, 10.0, false, 0, 0)
        val d = LocalDate.ofEpochDay(epochDay)
        // the data's periods end on the 28th of February, so 29 February (leap years) falls in the gap: take the period that started last
        val m0 = d.monthValue - 1; val d0 = d.dayOfMonth - 1
        val p = list.firstOrNull { it.covers(m0, d0) } ?: list.filter { it.fromMonth * 32 + it.fromDay <= m0 * 32 + d0 }.maxByOrNull { it.fromMonth * 32 + it.fromDay } ?: list.first()
        val spell = Math.floorDiv(epochDay, SPELL_DAYS.toLong())
        val h = mix(region.toLong(), spell)
        // weighted pick of the phenomenon
        val total = p.weights.values.sum()
        var r = unit(mix(h, 1)) * total
        var ph = Phenomenon.CLEAR
        for ((k, v) in p.weights) { r -= v; if (r <= 0.0) { ph = k; break } }
        val t = p.tMin + (p.tMax - p.tMin) * unit(mix(h, 2 + (epochDay - spell * SPELL_DAYS)))
        // snow only falls in the cold: warm "snow" is rain
        if (ph == Phenomenon.SNOW && t > 3.0) ph = Phenomenon.RAIN_LIGHT
        if (ph == Phenomenon.BLIZZARD && t > 0.0) ph = Phenomenon.SNOW
        val wet = ph == Phenomenon.RAIN_LIGHT || ph == Phenomenon.RAIN_HEAVY
        val mud = (wet || (t in 0.0..6.0 && ph == Phenomenon.CLEAR)) && t > 0.0 && unit(mix(h, 9)) < p.mud / (1.0 + p.mud)
        val cold = if (t <= EXTREME_COLD) 2 else if (t <= VERY_COLD) 1 else 0
        val heat = if (t >= EXTREME_HOT) 2 else if (t >= VERY_HOT) 1 else 0
        return RegionWeather(region, ph, t, mud, cold, heat)
    }

    /** One number of the weather's static modifier (`air_mission_efficiency`...), 0 when the state does not change it. Extreme cold and heat add their own. */
    fun mod(w: RegionWeather, key: String): Double {
        var v = 0.0
        w.phenomenon.modifier?.let { v += statics[it]?.get(key) ?: 0.0 }
        return v
    }

    /** Land modifiers of the ground state (`weather_mud`, `weather_extreme_cold`...): army speed, attrition, supply. */
    fun groundMod(w: RegionWeather, key: String): Double {
        var v = 0.0
        if (w.mud) v += statics["weather_mud"]?.get(key) ?: 0.0
        v += when (w.cold) { 2 -> statics["weather_extreme_cold"]?.get(key); 1 -> statics["weather_very_cold"]?.get(key); else -> null } ?: 0.0
        v += when (w.heat) { 2 -> statics["weather_extreme_hot"]?.get(key); 1 -> statics["weather_very_hot"]?.get(key); else -> null } ?: 0.0
        return v
    }

    companion object {
        const val SPELL_DAYS = 2
        const val EXTREME_COLD = -25.0
        const val VERY_COLD = -10.0
        const val VERY_HOT = 30.0
        const val EXTREME_HOT = 38.0

        private fun periodOf(b: Block): WeatherPeriod? {
            val bt = b.block("between")?.items() ?: return null
            if (bt.size < 2) return null
            fun md(s: String): Pair<Int, Int>? { val a = s.split('.'); if (a.size != 2) return null; return (a[1].toIntOrNull() ?: return null) to (a[0].toIntOrNull() ?: return null) }
            val (fm, fd) = md(bt[0]) ?: return null
            val (tm, td) = md(bt[1]) ?: return null
            val temp = b.block("temperature")?.numberItems() ?: listOf(10.0, 10.0)
            val w = LinkedHashMap<Phenomenon, Double>()
            w[Phenomenon.CLEAR] = b.double("no_phenomenon") ?: 1.0
            w[Phenomenon.RAIN_LIGHT] = b.double("rain_light") ?: 0.0
            w[Phenomenon.RAIN_HEAVY] = b.double("rain_heavy") ?: 0.0
            w[Phenomenon.SNOW] = b.double("snow") ?: 0.0
            w[Phenomenon.BLIZZARD] = b.double("blizzard") ?: 0.0
            w[Phenomenon.SANDSTORM] = b.double("sandstorm") ?: 0.0
            return WeatherPeriod(fm, fd, tm, td, temp.getOrElse(0) { 10.0 }, temp.getOrElse(1) { temp.getOrElse(0) { 10.0 } }, w, b.double("mud") ?: 0.0, b.double("arctic_water") ?: 0.0)
        }

        /** Parse the strategic region files for the `weather` blocks, the static weather modifiers and the weather positions. */
        fun load(root: DataRoot, mapHeight: Int): WeatherSystem {
            val periods = HashMap<Int, List<WeatherPeriod>>()
            for (f in root.listFiles("map/strategicregions", "txt")) {
                val sr = try { root.parse(f).root.block("strategic_region") } catch (_: Throwable) { null } ?: continue
                val id = sr.int("id") ?: continue
                val list = sr.block("weather")?.blocks("period")?.mapNotNull { periodOf(it) } ?: continue
                if (list.isNotEmpty()) periods[id] = list
            }
            val statics = HashMap<String, Map<String, Double>>()
            try {
                val top = root.parse(root.file("common/modifiers/00_static_modifiers.txt")).root
                for (n in top.keyed()) {
                    if (!n.key!!.startsWith("weather_")) continue
                    val b = n.block ?: continue
                    val m = LinkedHashMap<String, Double>()
                    for (e in b.keyed()) e.scalar?.asDouble()?.let { m[e.key!!] = it }
                    statics[n.key!!] = m
                }
            } catch (_: Throwable) { }
            val spots = ArrayList<WeatherSpot>()
            try {
                val f = root.file("map/weatherpositions.txt")
                if (f.isFile) for (line in f.readLines()) {
                    val p = line.trim().split(';')
                    if (p.size < 5) continue
                    val r = p[0].toIntOrNull() ?: continue
                    val x = p[1].toFloatOrNull() ?: continue
                    val z = p[3].toFloatOrNull() ?: continue
                    spots.add(WeatherSpot(r, x, mapHeight - z, p[4].trim() == "big"))
                }
            } catch (_: Throwable) { }
            return WeatherSystem(periods, statics, spots)
        }
    }
}
