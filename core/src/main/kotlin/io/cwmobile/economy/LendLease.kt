package io.cwmobile.economy

/** Equipment on its way from [from] to [to]; [left] days to go. */
class Shipment(val id: Int, val from: String, val to: String, val equipment: String, val amount: Double, var left: Double, val sea: Boolean, val convoys: Double)

class ShipmentSave(val id: Int, val from: String, val to: String, val equipment: String, val amount: Double, val left: Double, val sea: Boolean, val convoys: Double)
class LendLeaseSave(val shipments: List<ShipmentSave>, val nextId: Int, val given: Map<String, Double>, val received: Map<String, Double>, val lastAiDay: Int)

/**
 * Lend-lease (SIMPLIFIED): a country sends equipment from its stockpile to another country. The shipment leaves the stockpile at once and arrives after
 * [EcoRules.SHIP_DAYS_LAND] days to a land neighbour or [EcoRules.SHIP_DAYS_SEA] days otherwise (no route finding, no sinking by raiders). A sea shipment
 * holds `amount x` [EcoRules.LEND_CONVOYS_PER_UNIT] of the sender's convoys until it arrives (no convoys, no shipment). The gift is permanent (the game
 * lets the sender recall it and tracks war score and tension, which are not modelled). If the receiver is gone or at war with the sender on arrival the
 * equipment goes back to the sender. AI: once a month a country with a big stockpile of one equipment that is not at war sends a share to a faction
 * member at war that is short of it.
 */
class LendLease(private val sim: EconomySim) {
    val ships = ArrayList<Shipment>()
    val given = HashMap<String, Double>()
    val received = HashMap<String, Double>()
    private var nextId = 1
    var lastAiDay = -100
    var version = 0; private set

    /** Convoys of [tag] held by shipments in transit. */
    fun convoysInUse(tag: String) = ships.filter { it.from == tag && it.sea }.sumOf { it.convoys }

    fun inbound(tag: String) = ships.filter { it.to == tag }
    fun outbound(tag: String) = ships.filter { it.from == tag }

    /** Send [amount] units of [equipment] from [from] to [to]. Returns null on success, else the reason. */
    fun send(from: String, to: String, equipment: String, amount: Double): String? {
        if (from == to) return "cannot send to yourself"
        val a = sim.countries[from] ?: return "no economy"
        if (sim.countries[to] == null) return "that country cannot receive equipment"
        if (amount < 1.0) return "nothing to send"
        if (sim.atWarWith(from, to)) return "at war"
        val have = a.stock[equipment] ?: 0.0
        if (have + 1e-9 < amount) return "only ${have.toInt()} in the stockpile"
        val sea = !sim.landAdjacent(from, to)
        val need = if (sea) amount * EcoRules.LEND_CONVOYS_PER_UNIT else 0.0
        if (sea && convoysInUse(from) + need > sim.convoys(from) + 1e-9) return "not enough convoys (${(sim.convoys(from) - convoysInUse(from)).toInt()} free)"
        a.stock[equipment] = have - amount
        ships.add(Shipment(nextId++, from, to, equipment, amount, if (sea) EcoRules.SHIP_DAYS_SEA else EcoRules.SHIP_DAYS_LAND, sea, need))
        given.merge(from, amount, Double::plus)
        version++; sim.touch()
        return null
    }

    fun daily() {
        if (ships.isEmpty()) return
        val it = ships.iterator()
        var any = false
        while (it.hasNext()) {
            val s = it.next()
            s.left -= 1.0
            if (s.left > 0.0) continue
            it.remove(); any = true
            val dest = sim.countries[s.to]
            if (dest == null || sim.atWarWith(s.from, s.to)) {
                val src = sim.countries[s.from]
                if (src != null) src.stock.merge(s.equipment, s.amount, Double::plus)
                given.merge(s.from, -s.amount, Double::plus)
                if (s.from == sim.playerTag) sim.onNews?.invoke(s.from, "Lend-lease of ${s.amount.toInt()} ${sim.data.localisation.display(s.equipment)} returned")
            } else {
                dest.stock.merge(s.equipment, s.amount, Double::plus)
                received.merge(s.to, s.amount, Double::plus)
                if (s.to == sim.playerTag) sim.onNews?.invoke(s.to, "Lend-lease arrived: ${s.amount.toInt()} ${sim.data.localisation.display(s.equipment)} from ${sim.data.countryName(s.from)}")
            }
        }
        if (any) { version++; sim.touch() }
    }

    /** Monthly AI lend-lease between faction members. */
    fun aiMonthly(day: Int) {
        if (day - lastAiDay < 30) return
        lastAiDay = day
        val atWar = sim.countries.keys.filter { it != sim.playerTag && sim.wars?.isAtWar(it) == true }
        if (atWar.isEmpty()) return
        for (rcv in atWar) {
            val re = sim.countries[rcv] ?: continue
            if (re.stock.values.sum() > 4000.0) continue
            val donor = sim.countries.values.filter { it.tag != rcv && it.tag != sim.playerTag && sim.sameFaction(it.tag, rcv) && sim.wars?.isAtWar(it.tag) != true }
                .maxByOrNull { it.stock.values.sum() } ?: continue
            val (eq, have) = donor.stock.entries.filter { sim.defs.equipment[it.key]?.let { d -> sim.defs.categoryOf(d) == "equipment" } == true }.maxByOrNull { it.value }?.toPair() ?: continue
            if (have < 6000.0) continue
            send(donor.tag, rcv, eq, Math.floor(have * 0.2))
        }
    }

    fun toSave() = LendLeaseSave(ships.map { ShipmentSave(it.id, it.from, it.to, it.equipment, it.amount, it.left, it.sea, it.convoys) }, nextId, HashMap(given), HashMap(received), lastAiDay)

    fun restore(s: LendLeaseSave?) {
        ships.clear(); given.clear(); received.clear()
        if (s != null) {
            for (x in s.shipments) ships.add(Shipment(x.id, x.from, x.to, x.equipment, x.amount, x.left, x.sea, x.convoys))
            given.putAll(s.given); received.putAll(s.received); nextId = s.nextId; lastAiDay = s.lastAiDay
        } else { nextId = 1; lastAiDay = -100 }
        version++
    }

    fun clear() { ships.clear(); given.clear(); received.clear(); nextId = 1; lastAiDay = -100; version++ }
}
