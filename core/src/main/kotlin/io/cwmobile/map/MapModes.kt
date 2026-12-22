package io.cwmobile.map

import com.badlogic.gdx.graphics.Color

enum class MapMode(val label: String) {
    POLITICAL("Political"),
    STATES("States"),
    TERRAIN("Terrain"),
    SUPPLY("Supply"),
    SUPERIORITY("Air/Sea"),
}

/**
 * Per-province lookup data for one mode, indexed by province id.
 * [colors] are RGBA8888 (0xRRGGBBAA); [groups] are ids (0..65535) whose changes between neighbouring
 * pixels draw the strong border line.
 */
class ModeTables(val colors: IntArray, val groups: IntArray, val subs: IntArray, val kinds: IntArray, val occ: IntArray = IntArray(colors.size))

object MapModes {
    private const val SEA = 0x23466eFF
    private const val LAKE = 0x4a79a8FF
    private const val UNOWNED = 0x6b6b66FF
    private const val UNKNOWN = 0x000000FF
    const val GROUP_SEA = 0
    const val KIND_LAND = 0
    const val KIND_LAKE = 1
    const val KIND_SEA = 2
    const val GROUP_LAND_NONE = 65000

    fun build(mode: MapMode, m: MapModel): ModeTables {
        val n = m.provinces.size
        val colors = IntArray(n) { UNKNOWN }
        val groups = IntArray(n)
        val subs = IntArray(n)
        val kinds = IntArray(n)
        val occ = IntArray(n)
        for (p in m.provinces) {
            val id = p.id
            if (id == 0) continue
            when (mode) {
                MapMode.POLITICAL, MapMode.SUPPLY, MapMode.SUPERIORITY -> {
                    if (!p.isLand) {
                        colors[id] = if (p.isLake) LAKE else SEA; groups[id] = GROUP_SEA; kinds[id] = if (p.isLake) KIND_LAKE else KIND_SEA
                        // Air/Sea view: sea regions shaded by the player's naval dominance share there
                        if (mode == MapMode.SUPERIORITY && !p.isLake) { val s = m.regionShade?.invoke(id) ?: 0; if (s != 0) colors[id] = blend(SEA, s) }
                        continue
                    }
                    val owner = m.ownerOfProvince(id)
                    val rgb = m.countryColor(owner)
                    colors[id] = rgb?.let { pack(it.r, it.g, it.b) } ?: UNOWNED
                    if (mode == MapMode.SUPPLY) {
                        // supply of the player's land; everything else is the political colour darkened
                        val s = m.supplyShade?.invoke(id) ?: 0
                        colors[id] = if (s != 0) s else dim(colors[id])
                    }
                    if (mode == MapMode.SUPERIORITY) {
                        // land dimmed, tinted by the air superiority of the player's side over the region
                        val s = m.regionShade?.invoke(id) ?: 0
                        colors[id] = blend(dim(colors[id]), s)
                    }
                    groups[id] = owner?.let { m.tagIndex[it] } ?: GROUP_LAND_NONE
                    subs[id] = m.provinceState[id]
                    // occupied by another country: the shader stripes the owner's colour with the occupier's
                    m.occupierOf(id)?.let { o -> occ[id] = m.countryColor(o)?.let { pack(it.r, it.g, it.b) } ?: UNOWNED }
                }
                MapMode.STATES -> {
                    if (!p.isLand) { colors[id] = if (p.isLake) LAKE else SEA; groups[id] = GROUP_SEA; kinds[id] = if (p.isLake) KIND_LAKE else KIND_SEA; continue }
                    val st = m.provinceState[id]
                    colors[id] = if (st == 0) UNOWNED else stateColor(st)
                    groups[id] = if (st == 0) GROUP_LAND_NONE else st
                    subs[id] = groups[id]
                }
                MapMode.TERRAIN -> {
                    colors[id] = terrainColor(p.terrain)
                    groups[id] = if (p.isLand) terrainGroup(p.terrain) else GROUP_SEA
                    subs[id] = groups[id]
                    if (!p.isLand) kinds[id] = if (p.isLake) KIND_LAKE else KIND_SEA
                }
            }
        }
        return ModeTables(colors, groups, subs, kinds, occ)
    }

    /** [base] with [over] mixed in at 55 percent; [over] 0 leaves [base]. */
    private fun blend(base: Int, over: Int): Int {
        if (over == 0) return base
        fun ch(sh: Int) = (((base ushr sh) and 0xFF) * 45 + ((over ushr sh) and 0xFF) * 55) / 100
        return pack(ch(24), ch(16), ch(8))
    }

    private fun dim(c: Int): Int = pack(((c ushr 24) and 0xFF) * 45 / 100 + 20, ((c ushr 16) and 0xFF) * 45 / 100 + 20, ((c ushr 8) and 0xFF) * 45 / 100 + 20)

    fun pack(r: Int, g: Int, b: Int): Int = (r.coerceIn(0, 255) shl 24) or (g.coerceIn(0, 255) shl 16) or (b.coerceIn(0, 255) shl 8) or 0xFF

    /** Deterministic distinct-ish colour for a state id (golden-ratio hue walk). */
    fun stateColor(stateId: Int): Int {
        val hue = (stateId * 0.61803398875f) % 1f
        val sat = 0.45f + 0.25f * (((stateId * 7) % 5) / 4f)
        val v = 0.62f + 0.3f * (((stateId * 3) % 4) / 3f)
        val c = Color().fromHsv(hue * 360f, sat, v)
        return pack((c.r * 255f).toInt(), (c.g * 255f).toInt(), (c.b * 255f).toInt())
    }

    private val TERRAIN = mapOf(
        "plains" to 0xb5c26aFF.toInt(),
        "forest" to 0x3f7a3fFF,
        "hills" to 0x9c8a55FF.toInt(),
        "mountain" to 0x7d7468FF,
        "desert" to 0xdcc58aFF.toInt(),
        "marsh" to 0x5f8f7bFF,
        "jungle" to 0x1f5f2cFF,
        "urban" to 0x888888FF.toInt(),
        "ocean" to SEA,
        "lakes" to LAKE,
        "unknown" to UNKNOWN,
    )

    fun terrainColor(terrain: String): Int = TERRAIN[terrain] ?: run {
        val h = terrain.hashCode()
        pack(80 + (h and 0x7F), 80 + ((h shr 7) and 0x7F), 80 + ((h shr 14) and 0x7F))
    }

    private fun terrainGroup(t: String): Int = 1 + (t.hashCode() and 0x7FFF)
}
