package io.cwmobile.flow

import io.cwmobile.data.DataRoot
import io.cwmobile.military.WarBook
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AlertRulesTest {
    private fun ids(f: AlertFacts, cats: Map<String, AlertCategory> = emptyMap()) = AlertRules.evaluate(f, cats).map { it.id }

    @Test fun quietCountryHasNoAlerts() {
        assertTrue(AlertRules.evaluate(AlertFacts()).isEmpty())
    }

    @Test fun noFocusOnlyWhenAFocusCanBeStarted() {
        val f = AlertFacts().apply { hasFocusTree = true; focusAvailable = true }
        assertEquals(listOf(AlertId.NO_FOCUS), ids(f))
        f.focusActive = true
        assertTrue(ids(f).isEmpty())
        f.focusActive = false; f.focusAvailable = false  // nothing available (all done or locked): no alert
        assertTrue(ids(f).isEmpty())
        f.hasFocusTree = false; f.focusAvailable = true  // a country without a tree never alerts
        assertTrue(ids(f).isEmpty())
    }

    @Test fun researchAndFactoryAlertsCarryCounts() {
        val f = AlertFacts().apply { freeResearchSlots = 2; freeCiv = 17; freeMil = 3; militaryFactories = 10; productionLines = 4 }
        val a = AlertRules.evaluate(f).associateBy { it.id }
        assertEquals(2, a[AlertId.NO_RESEARCH]!!.count)
        assertEquals(17, a[AlertId.FREE_CIV]!!.count)
        assertEquals(3, a[AlertId.FREE_MIL]!!.count)
        assertFalse(AlertId.NO_PRODUCTION in a)
        // military factories but no production line at all
        f.productionLines = 0
        assertTrue(AlertId.NO_PRODUCTION in ids(f))
        // no military factories: nothing to produce with, nothing to say
        f.militaryFactories = 0; f.freeMil = 0
        assertFalse(AlertId.NO_PRODUCTION in ids(f))
    }

    @Test fun missingEquipmentNeedsAShortageAndDivisionsBelowStrengthOrAQueue() {
        val f = AlertFacts().apply { divisionsLackingEquipment = 5 }
        assertFalse(AlertId.NO_EQUIPMENT in ids(f))  // weak divisions without a shortage: they are only fighting
        f.shortageArchetype = "infantry_equipment"
        val a = AlertRules.evaluate(f).first { it.id == AlertId.NO_EQUIPMENT }
        assertEquals(5, a.count); assertEquals(listOf("infantry_equipment"), a.lines)
        val q = AlertFacts().apply { queuedWaiting = 2 }
        assertEquals(2, AlertRules.evaluate(q).first { it.id == AlertId.NO_EQUIPMENT }.count)
    }

    @Test fun notTrainingNeedsTheManpowerToTrain() {
        val f = AlertFacts().apply { trainingJobs = 0; manpower = 500_000.0 }
        assertTrue(AlertId.NOT_TRAINING in ids(f))
        f.trainingJobs = 1
        assertFalse(AlertId.NOT_TRAINING in ids(f))
        f.trainingJobs = 0; f.manpower = 100.0
        assertFalse(AlertId.NOT_TRAINING in ids(f))
    }

    @Test fun fewManpowerOnlyAtWar() {
        val f = AlertFacts().apply { manpower = 1000.0 }
        assertFalse(AlertId.FEW_MANPOWER in ids(f))
        f.atWar = true
        assertTrue(AlertId.FEW_MANPOWER in ids(f))
        f.manpower = AlertFacts.FEW_MANPOWER + 1
        assertFalse(AlertId.FEW_MANPOWER in ids(f))
        f.manpower = -1.0  // economy not built yet: unknown, no alert
        assertFalse(AlertId.FEW_MANPOWER in ids(f))
    }

    @Test fun supplyDecisionsAndWarAlerts() {
        val f = AlertFacts().apply {
            lowSupplyDivisions = 3; veryLowSupplyDivisions = 1; unassignedDivisions = 30; hostileProvinces = 2
            decisions = listOf("a", "b"); decisionsTimeout = listOf("x" to 3); enemyWargoals = listOf("Poland"); availableWargoals = listOf("Austria")
            resourceDeficits = listOf("Oil")
        }
        val a = AlertRules.evaluate(f)
        val by = a.associateBy { it.id }
        assertEquals(3, by[AlertId.LOW_SUPPLY]!!.count); assertEquals(1, by[AlertId.VERY_LOW_SUPPLY]!!.count)
        assertEquals(30, by[AlertId.UNASSIGNED]!!.count); assertEquals(2, by[AlertId.HOSTILE_TROOPS]!!.count)
        assertEquals(2, by[AlertId.DECISIONS]!!.count); assertEquals(listOf("x (3)"), by[AlertId.DECISION_TIMEOUT]!!.lines)
        assertEquals(listOf("Poland"), by[AlertId.ENEMY_WARGOAL]!!.lines)
        assertEquals(listOf("Oil"), by[AlertId.LACK_RESOURCES]!!.lines)
    }

    @Test fun sortedHighThenMediumThenLowAndCategoriesCanBeOverridden() {
        val f = AlertFacts().apply { freeCiv = 1; lowSupplyDivisions = 1; veryLowSupplyDivisions = 1 }
        val a = AlertRules.evaluate(f)
        assertEquals(listOf(AlertCategory.HIGH, AlertCategory.MEDIUM, AlertCategory.LOW), a.map { it.category })
        // the category comes from the user's common/alerts.txt when it names the alert
        val b = AlertRules.evaluate(f, mapOf("alert_free_civilian_factories" to AlertCategory.HIGH))
        assertEquals(AlertCategory.HIGH, b.first { it.id == AlertId.FREE_CIV }.category)
    }

    @Test fun signatureChangesWithCountAndCategory() {
        val a = Alert(AlertId.FREE_CIV, AlertCategory.LOW, 3, emptyList())
        assertTrue(a.signature != Alert(AlertId.FREE_CIV, AlertCategory.LOW, 4, emptyList()).signature)
        assertTrue(a.signature != Alert(AlertId.FREE_CIV, AlertCategory.HIGH, 3, emptyList()).signature)
        assertEquals(a.signature, Alert(AlertId.FREE_CIV, AlertCategory.LOW, 3, listOf("x")).signature)
    }

    @Test fun categoriesAreReadFromTheUsersFileAndTheFrameStripHasEnoughFrames() {
        val root = DataRoot(System.getenv("CW_DATA_ROOT")?.let { File(it) } ?: return)
        if (!root.isValid) return
        val cats = AlertRules.loadCategories(root)
        assertEquals(AlertCategory.HIGH, cats["alert_very_low_supply"])
        assertEquals(AlertCategory.MEDIUM, cats["alert_low_supply"])
        assertEquals(AlertCategory.LOW, cats["alert_free_civilian_factories"])
        // the icon strip has 70 frames (interface/alerts.gfx): every alert names a frame inside it
        for (id in AlertId.values()) assertTrue(id.frame in 0 until 70, id.name)
        // the game's own alert texts exist for the alerts that name them
        val loc = io.cwmobile.data.Localisation.load(root)
        for (id in listOf(AlertId.NO_FOCUS, AlertId.NO_RESEARCH, AlertId.FREE_MIL, AlertId.LOW_SUPPLY, AlertId.UNASSIGNED, AlertId.DECISIONS, AlertId.FEW_MANPOWER))
            assertTrue(loc.has(id.locKey + "_instant"), id.locKey)
    }
}

class MessageLogTest {
    @Test fun repeatedLinesOfTheSameDayCountUp() {
        val l = MessageLog()
        l.add(10, "Battle for Berlin begins"); l.add(10, "Battle for Berlin begins"); l.add(11, "Battle for Berlin begins")
        assertEquals(2, l.entries.size); assertEquals(2, l.entries[0].count); assertEquals(1, l.entries[1].count)
        assertEquals(2, l.unread)
        l.markRead(); assertEquals(0, l.unread)
    }

    @Test fun capacityDropsTheOldestAndBlankIsIgnored() {
        val l = MessageLog(capacity = 3)
        for (i in 1..5) l.add(i.toLong(), "line $i")
        l.add(9, "   ")
        assertEquals(listOf("line 3", "line 4", "line 5"), l.entries.map { it.text })
        assertEquals(listOf("line 5", "line 4", "line 3"), l.newestFirst().map { it.text })
    }

    @Test fun classificationAndFilter() {
        assertEquals(MsgKind.WAR, MsgKind.classify("Poland has capitulated"))
        assertEquals(MsgKind.DIPLOMACY, MsgKind.classify("Germany joined the faction"))
        assertEquals(MsgKind.POLITICS, MsgKind.classify("Focus completed: x"))
        assertEquals(MsgKind.ECONOMY, MsgKind.classify("Construction finished: factory"))
        assertEquals(MsgKind.SYSTEM, MsgKind.classify("Quick saved"))
        val l = MessageLog()
        l.add(1, "Poland has capitulated"); l.add(1, "Quick saved")
        assertEquals(listOf("Poland has capitulated"), l.newestFirst(MsgKind.WAR).map { it.text })
    }
}

class WarHistoryTest {
    @Test fun trackedWarsEndWithAWinnerFromTheCapitulations() {
        val book = WarBook(); val h = WarHistory()
        val w = book.declare("GER", "POL", 100)!!
        h.poll(book, 100)
        assertEquals(1, h.records.size); assertTrue(h.records[0].running)
        w.attackers.add("ITA"); w.defenders.add("FRA")
        h.poll(book, 101)  // joiners are added to the record
        assertEquals(linkedSetOf("GER", "ITA"), h.records[0].attackers); assertEquals(linkedSetOf("POL", "FRA"), h.records[0].defenders)
        // the whole defending side capitulates: the war leaves the book
        book.capitulated.addAll(listOf("POL", "FRA")); book.leave("POL"); book.leave("FRA")
        h.poll(book, 150)
        val r = h.records[0]
        assertFalse(r.running); assertEquals(150L, r.endDay); assertEquals("attackers won", r.result)
        assertEquals("won", h.outcomeFor(r, "ITA")); assertEquals("lost", h.outcomeFor(r, "POL")); assertNull(h.outcomeFor(r, "USA"))
    }

    @Test fun whitePeaceAndSaveRoundTrip() {
        val book = WarBook(); val h = WarHistory()
        book.declare("GER", "POL", 5); h.poll(book, 5)
        book.makePeace("GER", "POL"); h.poll(book, 20)
        assertEquals("white peace", h.records[0].result)
        val st = FlowState(); st.wars.restore(h.records)
        val back = FlowState(); back.restore(st.toSave())
        assertEquals("white peace", back.wars.records[0].result); assertEquals(20L, back.wars.records[0].endDay)
    }

    @Test fun ledgerHistoryKeepsOneSampleAMonthAndDropsAnotherTimeline() {
        val h = LedgerHistory()
        fun s(day: Long) = LedgerSample(day, 1, 1, 1, 1, 1, 1, 0.0, 0, false)
        assertTrue(h.offer(s(100))); assertFalse(h.offer(s(110))); assertTrue(h.offer(s(130)))
        assertEquals(2, h.samples.size)
        assertTrue(h.offer(s(90)))  // an earlier game was loaded: the later samples do not belong to this timeline
        assertEquals(listOf(90L), h.samples.map { it.epochDay })
    }
}
