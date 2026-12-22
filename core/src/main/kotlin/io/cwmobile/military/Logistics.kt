package io.cwmobile.military

/**
 * What the war simulation needs from the economy to reinforce divisions: equipment from the national stockpile and manpower from the pool.
 * Implemented by [io.cwmobile.economy.EconomySim]; when the war simulation has none it falls back to its old manpower approximation.
 */
interface Logistics {
    /**
     * Try to give a division of [tag] a strength gain of up to [wanted] (a fraction of a full division). A full division needs
     * [needs] (equipment archetype -> units) and [manpower]. Takes what is available from the stockpile and the pool and returns the
     * fraction actually delivered (0..[wanted]).
     */
    fun draw(tag: String, needs: Map<String, Int>, manpower: Double, wanted: Double): Double

    /** What the last [draw] took: equipment archetype -> variant id -> units (empty when nothing was drawn or the implementation does not track variants). */
    val lastDraw: Map<String, Map<String, Double>> get() = emptyMap()

    /**
     * Equipment upgrade: swap [units] of [replaced] (a variant of archetype [arch] a division holds) for the newest variant in the stockpile of [tag]
     * that is newer than it; the replaced equipment goes back to the stockpile. Returns (new variant id, units swapped) or null when there is none.
     */
    fun upgrade(tag: String, arch: String, units: Double, replaced: String): Pair<String, Double>? = null

    /** Equipment [units] of variant [variantId] came back to the stockpile of [tag] (the part of a battle loss that was not destroyed). */
    fun returnEquipment(tag: String, variantId: String, units: Double) {}

    /** Manpower left in the pool of [tag]. */
    fun manpowerLeft(tag: String): Double
}
