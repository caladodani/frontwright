package io.cwmobile.fx

import io.cwmobile.data.Defines
import io.cwmobile.military.War
import io.cwmobile.military.WarListener
import io.cwmobile.military.WarSim

/**
 * Connects the war simulation to the script world: a declaration raises the world tension and calls the factions, a war that ends
 * lowers it and starts truces, a capitulation opens a peace conference, province captures and destroyed strength fill the war
 * contribution that sizes each winner score. Created by [FxWorld.bindSim].
 */
class FxWar(private val fx: FxWorld, private val sim: WarSim) : WarListener {
    private fun def(name: String, d: Double) = Defines.number(fx.data.root, name, d)

    override fun warStarted(war: War) {
        val withGoal = fx.dip.cbUsed.contains(war.attacker to war.defender)
        fx.tension.warDeclared(war.id, war.attacker, war.defender, withGoal)
        fx.onActions.fire("on_declare_war", war.attacker, war.defender)
        fx.onActions.fire("on_war_relation_added", war.attacker, war.defender)
        fx.onActions.fire("on_war", war.attacker, war.defender)
        fx.onActions.fire("on_war", war.defender, war.attacker)
        // the opinion of the defender and of its friends: unilateral aggression
        fx.opinions.add(war.defender, war.attacker, "unilateral_war", days = 730)
        // subjects of the attacker follow it, then the factions are called
        for (h in fx.autoHelpers(war.attacker)) if (h != war.defender && !war.involves(h) && !sim.wars.atWar(h, war.defender)) sim.joinWar(h, war, true)
        fx.dip.callsToArms(war) { tag, attackers -> sim.joinWar(tag, war, attackers) }
    }

    override fun joined(war: War, tag: String, attackers: Boolean) {
        if (attackers) fx.tension.joinedAttackers(war.id, tag, war.defender)
        val foe = if (attackers) war.defender else war.attacker
        fx.onActions.fire("on_war", tag, foe)
        fx.onActions.fire("on_war_relation_added", if (attackers) tag else foe, if (attackers) foe else tag)
        fx.changed()
    }

    override fun warEnded(war: War) {
        fx.tension.warEnded(war.id)
        for (c in (war.attackers + war.defenders).toList()) fx.onActions.fire("on_peace", c, null)
        // a truce between every country of one side and every country of the other (white peace; a capitulation is handled by the conference)
        for (a in war.attackers) for (d in war.defenders) if (a != d) fx.dip.addTruce(a, d)
    }

    override fun capitulated(tag: String, winners: Map<String, Double>): Boolean {
        val top = winners.maxByOrNull { it.value }?.key
        fx.onActions.fire("on_capitulation_immediate", tag, top)
        fx.onActions.fire("on_capitulation", tag, top)
        if (winners.isEmpty()) return false
        val hold = fx.peace.holdForPlayer
        fx.peace.open(tag, winners) { c -> hold && fx.playerTag in c.winners }
        return true
    }

    override fun provinceScore(province: Int): Double {
        val st = sim.territory.stateOf(province)
        val n = Math.max(1, sim.territory.provincesOfState(st).size)
        val worth = if (st == 0) 0.0 else fx.peace.stateWorth(st)
        return def("WAR_SCORE_PROVINCE_FACTOR", 4.0) * (def("VICTORY_POINT_WORTH_FACTOR_WARSCORE", 0.2) * sim.territory.victoryPoints(province) + def("PROVINCE_WORTH_FROM_STATE_VALUE_FACTOR_WARSCORE", 0.2) * worth / n)
    }

    /** WAR_SCORE_LAND_DAMAGE_FACTOR per point of strength; one division is about 10 points here (the PC counts equipment and manpower, this engine only the strength fraction). */
    override fun damageScore(lossFraction: Double): Double = def("WAR_SCORE_LAND_DAMAGE_FACTOR", 0.1) * lossFraction * 10.0
}
