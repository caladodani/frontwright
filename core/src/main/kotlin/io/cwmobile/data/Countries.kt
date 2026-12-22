package io.cwmobile.data

import io.cwmobile.script.Block

/** Static country definition: tag, map colour, UI colour, graphical culture. */
data class CountryDef(
    val tag: String,
    val file: String?,
    val color: Rgb,
    val colorUi: Rgb,
    val graphicalCulture: String?,
    val graphicalCulture2d: String?,
)

object CountryTags {
    /** common/country_tags (all .txt): `TAG = "countries/Name.txt"`. Insertion-ordered. */
    fun load(root: DataRoot): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (f in root.listFiles("common/country_tags", "txt")) {
            for (n in root.parse(f).root.entries) {
                val k = n.key ?: continue
                val v = n.scalar?.text ?: continue
                out[k] = v
            }
        }
        return out
    }
}

object Countries {
    private val DEFAULT = Rgb(128, 128, 128)

    /** Loads every tag's definition + colors.txt. */
    fun load(root: DataRoot, tags: Map<String, String> = CountryTags.load(root)): Map<String, CountryDef> {
        val colors: Block = root.parse("common/countries/colors.txt").root
        val out = LinkedHashMap<String, CountryDef>(tags.size * 2)
        for ((tag, path) in tags) {
            val f = root.file("common/$path")
            val b = if (f.isFile) root.parse(f).root else null
            val c = colors.block(tag)
            val fileColor = Rgb.fromBlock(b?.block("color"))
            val color = Rgb.fromBlock(c?.block("color")) ?: fileColor ?: DEFAULT
            val ui = Rgb.fromBlock(c?.block("color_ui")) ?: color
            out[tag] = CountryDef(tag, path, color, ui, b?.string("graphical_culture"), b?.string("graphical_culture_2d"))
        }
        return out
    }
}
