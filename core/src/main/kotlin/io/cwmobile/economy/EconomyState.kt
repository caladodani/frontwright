package io.cwmobile.economy

/** One production line: [factories] military factories build [equipment]; [progress] is the fraction of the next unit, [efficiency] a percentage. */
class ProdLine(val id: Int, var equipment: String, var factories: Int, var progress: Double, var efficiency: Double) {
    /** Units made since the line started (for the panel). */
    var made = 0.0
    /** Units per day at the last tick. */
    var perDay = 0.0
    /** Speed factor of the last tick because of missing resources (1.0 = none missing). */
    var resourceFactor = 1.0
}

/** One research slot: the technology being researched, its progress in research points, and the points saved while the slot was empty. */
class ResearchSlot(var tech: String? = null, var progress: Double = 0.0, var saved: Double = 0.0) {
    /** Extra research speed (0.5 = +50%) of the technology bonus claimed when the research started. */
    var boost = 0.0
}

/** A construction project: one level of [building] in [state] (province [province] for provincial buildings, else 0). */
class BuildJob(val id: Int, val building: String, val state: Int, val province: Int, val cost: Double) {
    var progress = 0.0
    /** Civilian factories working on it at the last tick. */
    var factories = 0
}

/** A division in training: [left] of [total] days to go; [manpower] was taken from the pool when it was ordered. */
class TrainJob(val id: Int, val template: String, val province: Int, val total: Double, var left: Double, val manpower: Double) {
    /** True while the training is done but too little equipment is in the stockpile to deploy. */
    var waiting = false
}

/** The economy of one country. */
class CountryEco(val tag: String) {
    val stock = LinkedHashMap<String, Double>()
    val lines = ArrayList<ProdLine>()
    var manpower = 0.0
    var researched = HashSet<String>()
    val slots = ArrayList<ResearchSlot>()
    val builds = ArrayList<BuildJob>()
    val training = ArrayList<TrainJob>()
    var conscription = 0.015
    var consumerShare = 0.35

    // ---- daily aggregates, recomputed from the territory (not saved)
    var civ = 0; var mil = 0; var dock = 0
    var population = 0.0
    var consumerFactories = 0
    var civFree = 0
    var civUsed = 0
    var resources: Map<String, Double> = emptyMap()
    var resourceUse: Map<String, Double> = emptyMap()
    /** Share of the imports that arrived at the last production step (1.0 = all; convoy losses lower it), for the panels. Not saved. */
    var importShare = 1.0
    var states = 0
    /** Equipment archetype the last replenishment lacked, and the day count since (for the panel). */
    var shortage: String? = null
    var manpowerShort = false
    var lastManpowerGain = 0.0
    /** Equipment units and manpower given to divisions as reinforcements since the game began (for the log and panels). */
    var drawnEquipment = 0.0
    var drawnManpower = 0.0

    // ---- trade, repair and occupation results of the last day (not saved, recomputed by the daily tick)
    /** Units a day of each resource bought and sold, and the civilian factories paid for imports / kept from exports. */
    var imports: Map<String, Double> = emptyMap()
    var exports: Map<String, Double> = emptyMap()
    var tradePaid = 0.0
    var tradeGained = 0.0
    var convoysNeeded = 0.0
    /** Civilian factories that repaired damaged buildings. */
    var repairFactories = 0
    /** Resources that the production lines miss after trade: resource -> units a day short. */
    var deficit: Map<String, Double> = emptyMap()
    /** Share (0..1) of full speed the weakest line runs at because of missing resources, and the average efficiency lost to it. */
    var worstResourceFactor = 1.0

    var nextLineId = 1

    fun used() = lines.sumOf { it.factories }
    fun stockOf(id: String) = stock[id] ?: 0.0
}

// ---------------------------------------------------------------- save state

class LineSave(val id: Int, val equipment: String, val factories: Int, val progress: Double, val efficiency: Double, val made: Double)
class SlotSave(val tech: String?, val progress: Double, val saved: Double, val boost: Double = 0.0)
class BuildSave(val id: Int, val building: String, val state: Int, val province: Int, val cost: Double, val progress: Double)
class TrainSave(val id: Int, val template: String, val province: Int, val total: Double, val left: Double, val manpower: Double)
class CountrySave(
    val tag: String, val manpower: Double, val stock: Map<String, Double>, val lines: List<LineSave>, val researched: List<String>,
    val slots: List<SlotSave>, val builds: List<BuildSave>, val training: List<TrainSave>, val nextLineId: Int,
)
/** A division trained in game: re-created on load before the war state (strength, organisation) is applied. */
class DeployedSave(val id: Int, val owner: String, val template: String, val province: Int)

/** Everything the economy needs in a save. Absent in old saves (then the economy starts from the scenario). */
class EconomySave(
    val countries: List<CountrySave>,
    /** state id, building, extra levels. */
    val stateBuildings: List<Triple<Int, String, Int>>,
    /** province id, building, extra levels. */
    val provinceBuildings: List<Triple<Int, String, Int>>,
    val deployed: List<DeployedSave>,
    val nextJobId: Int,
    val day: Int,
    /** Trade, occupation, damaged buildings and lend-lease as one JSON text (see [EconExtCodec]); null in saves from before they existed. */
    val ext: String? = null,
)
