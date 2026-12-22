package io.cwmobile.data

/** Reads single numeric constants (`NAME = 0.5,`) from the lua files in common/defines; later files override earlier ones. */
object Defines {
    private val cache = HashMap<String, Map<String, Double>>()

    private fun all(root: DataRoot): Map<String, Double> = synchronized(cache) {
        cache.getOrPut(root.toString()) {
            val out = HashMap<String, Double>()
            val re = Regex("""^\s*([A-Z0-9_]+)\s*=\s*(-?[0-9.]+)\s*,""")
            for (f in root.listFiles("common/defines", "lua")) {
                for (line in f.readLines()) re.find(line)?.let { m -> m.groupValues[2].toDoubleOrNull()?.let { out[m.groupValues[1]] = it } }
            }
            out
        }
    }

    fun number(root: DataRoot, name: String, default: Double): Double = all(root)[name] ?: default
}
