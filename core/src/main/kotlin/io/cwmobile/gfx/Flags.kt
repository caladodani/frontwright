package io.cwmobile.gfx

import io.cwmobile.data.DataRoot

enum class FlagSize(val dir: String, val pixelW: Int, val pixelH: Int) {
    LARGE("gfx/flags", 82, 52),
    MEDIUM("gfx/flags/medium", 41, 26),
    SMALL("gfx/flags/small", 10, 7),
}

/** Resolves flag file names: gfx/flags[/medium|/small]/<TAG>[_<ideology>].tga with sensible fallbacks. */
class FlagProvider(private val root: DataRoot) {
    private val cache = HashMap<String, String?>()
    private val listings = HashMap<FlagSize, Map<String, String>>()

    /**
     * Relative path of the best matching flag, or null if the install has none.
     * Order: TAG_ideology, TAG, TAG_neutrality, TAG_democratic, TAG_communism, TAG_fascism.
     */
    fun path(tag: String, ideology: String? = null, size: FlagSize = FlagSize.LARGE): String? {
        val key = "$tag|${ideology ?: ""}|${size.ordinal}"
        if (cache.containsKey(key)) return cache[key]
        val candidates = ArrayList<String>()
        if (!ideology.isNullOrEmpty()) candidates.add("${tag}_$ideology")
        candidates.add(tag)
        for (i in listOf("neutrality", "democratic", "communism", "fascism")) candidates.add("${tag}_$i")
        var found: String? = null
        if (root.dir != null) {
            val names = listings.getOrPut(size) { root.file(size.dir).list()?.associateBy { it.lowercase() } ?: emptyMap() }
            for (c in candidates) {
                val n = names["${c.lowercase()}.tga"] ?: continue
                found = "${size.dir}/$n"; break
            }
        }
        cache[key] = found
        return found
    }
}
