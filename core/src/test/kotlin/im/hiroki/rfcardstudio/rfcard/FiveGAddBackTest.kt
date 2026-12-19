package im.hiroki.rfcardstudio.rfcard

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class FiveGAddBackTest {

    private val hundred = (1..100).map { "n$it+n200" }
    private val n41 = mapOf(0 to "NR 41", 1 to "LTE 3")
    private val n28 = mapOf(0 to "NR 28", 1 to "LTE 3")

    /**
     * A phone by rule: [crash], [astray] (it registers on n28 instead of n41) and [unseen] say of the groups a build
     * gives back whether it does that. It keeps what [FiveGAddBack.Bench.keep] is given, as the app does.
     */
    private class Phone(
        val crash: (Set<String>) -> Boolean = { false },
        val astray: (Set<String>) -> Boolean = { false },
        val unseen: (Set<String>, Int) -> Boolean = { _, _ -> false },
        val stopAfter: Int = Int.MAX_VALUE,
        val breakAt: Int = Int.MAX_VALUE,
    ) : FiveGAddBack.Bench {
        var inPlace: Set<String>? = null
        val written = ArrayList<List<String>?>()
        val records = ArrayList<JSONObject>()
        var plan: String? = null
        var baseline: Map<Int, String>? = null
        var watches = 0
        val phases = ArrayList<FiveGAddBack.Phase>()

        override fun write(groups: List<String>?): String {
            written += groups
            inPlace = groups?.toSet()
            return groups?.sorted()?.joinToString(",")?.let { "sha:$it" } ?: "sha:before"
        }

        override fun watch(): FiveGAddBack.Seen {
            if (++watches == breakAt) throw IllegalStateException("the app was closed")
            val now = inPlace!!
            return when {
                unseen(now, watches) -> FiveGAddBack.Seen(emptyList(), null, problem = "the modem did not come back")
                crash(now) -> FiveGAddBack.Seen(listOf("trm_rf_alloc.cpp:2441:RF alloc returned FALSE for bands: 0x80 0x0 0x0"), null)
                else -> FiveGAddBack.Seen(emptyList(), if (astray(now)) mapOf(0 to "NR 28", 1 to "LTE 3") else mapOf(0 to "NR 41", 1 to "LTE 3"), listOf("PrimaryServing 100000"))
            }
        }

        override fun stopAsked() = records.size > stopAfter
        override fun now() = 1_797_000_000_000L + 1_000L * records.size
        override fun keep(plan: String?, baseline: Map<Int, String>?, record: String) {
            this.plan = plan
            this.baseline = baseline
            records += JSONObject(record)
        }

        override fun show(phase: FiveGAddBack.Phase, plan: FiveGAddBack.Plan?, step: FiveGAddBack.Step?) {
            phases += phase
        }

        fun saved() = FiveGAddBack.Saved(FiveGAddBack.Plan.parse(plan!!)!!, baseline!!, records.size)
    }

    /** Runs [plan] against a modem that fails any build with one of [bad]; the trials it took. */
    private fun follow(plan: FiveGAddBack.Plan, bad: Set<String>): Int {
        while (true) {
            val step = plan.next() ?: break
            if ((step.with + step.groups).any { it in bad }) plan.failed(FiveGAddBack.Cause.CRASH) else plan.passed()
        }
        return plan.trials
    }

    @Test
    fun withNothingWrongOneTrialGivesEveryGroupBack() {
        val plan = FiveGAddBack.Plan(hundred)
        assertEquals(1, follow(plan, emptySet()))
        assertEquals(hundred, plan.kept)
        assertTrue(plan.out.isEmpty() && plan.undecided.isEmpty())
        assertNull(plan.stopped)
    }

    @Test
    fun oneBadGroupInAHundredIsLeftOutInSixteenTrials() {
        for (bad in listOf("n1+n200", "n37+n200", "n100+n200")) {
            val plan = FiveGAddBack.Plan(hundred)
            val trials = follow(plan, setOf(bad))
            assertTrue("$bad took $trials trials", trials <= 16)
            assertEquals(listOf(bad), plan.out.map { it.group })
            assertEquals(hundred.toSet() - bad, plan.kept.toSet())
            // It failed with others kept, so it was tried again alone, and failed there too.
            assertEquals(FiveGAddBack.Verdict.FAILED, plan.out.single().alone)
        }
    }

    @Test
    fun noMoreTrialsThanTheLimit() {
        val bad = hundred.filterIndexed { i, _ -> i % 2 == 0 }.toSet()
        val plan = FiveGAddBack.Plan(hundred, limit = 12)
        assertEquals(12, follow(plan, bad))
        assertEquals("the limit of 12 trials", plan.stopped)
        assertTrue(plan.kept.none { it in bad })
        assertEquals(100, plan.kept.size + plan.out.size + plan.undecided.size)
    }

    @Test
    fun aPlanGoesOnFromItsText() {
        val bad = setOf("n37+n200", "n38+n200")
        val whole = FiveGAddBack.Plan(hundred).also { follow(it, bad) }
        val plan = FiveGAddBack.Plan(hundred)
        repeat(6) {
            val step = plan.next()!!
            if (it == 2) plan.inconclusive() else if ((step.with + step.groups).any { g -> g in bad }) plan.failed(FiveGAddBack.Cause.CRASH) else plan.passed()
        }
        val again = FiveGAddBack.Plan.parse(plan.text())!!
        assertEquals(plan.text(), again.text())
        follow(again, bad)
        assertEquals(whole.kept, again.kept)
        assertEquals(whole.out.map { Triple(it.group, it.with, it.alone) }, again.out.map { Triple(it.group, it.with, it.alone) })
        assertNull(FiveGAddBack.Plan(emptyList()).next())
        assertNull(FiveGAddBack.Plan.parse("kept n1"))
        assertNull(FiveGAddBack.Plan.parse("trials 1 0 0 40\nstopped \nkept x"))
    }

    @Test
    fun twoTrialsInARowThatTellNothingStopThePlan() {
        val plan = FiveGAddBack.Plan(hundred)
        plan.next()
        plan.inconclusive()
        assertNull(plan.stopped)
        assertEquals(hundred, plan.next()!!.groups)
        plan.inconclusive()
        assertEquals("two trials in a row told nothing", plan.stopped)
        assertNull(plan.next())
        assertTrue(plan.kept.isEmpty() && plan.out.isEmpty())
        assertEquals(hundred, plan.undecided)
    }

    @Test
    fun aBandSetReadsBackFromItsName() {
        val bands = setOf(1 to 3, 2 to 41, 2 to 28)
        assertEquals("b3+n28+n41", RfCardEndc.bandSetName(bands))
        assertEquals(bands, RfCardEndc.parseBandSet("b3+n28+n41"))
        assertEquals(setOf(setOf(2 to 41), bands), FiveGAddBack.wholeBands(listOf("n41", "b3+n28+n41")))
    }

    @Test
    fun backIsTheSameNrBandsOrTheSameTechnology() {
        assertTrue(FiveGAddBack.back(n41, n41))
        assertFalse("n28 for n41", FiveGAddBack.back(n41, n28))
        assertFalse("LTE for NR", FiveGAddBack.back(n41, mapOf(0 to "LTE 3", 1 to "LTE 3")))
        assertTrue("another LTE band", FiveGAddBack.back(n41, mapOf(0 to "NR 41", 1 to "LTE 7")))
        assertFalse("not registered", FiveGAddBack.back(n41, mapOf(0 to "NR 41", 1 to "")))
        assertTrue("a SIM that was not registered is not waited for", FiveGAddBack.back(mapOf(0 to "NR 41", 1 to ""), mapOf(0 to "NR 41")))
        assertFalse(FiveGAddBack.registered(mapOf(0 to "", 1 to "")))
        assertEquals("SIM 1 NR 41, SIM 2 LTE 3", FiveGAddBack.servingText(n41))
        assertEquals("not read", FiveGAddBack.servingText(null))
    }

    @Test
    fun withNothingWrongTheWholeTestIsFourRestarts() {
        val phone = Phone()
        val outcome = FiveGAddBack.run(phone, hundred)
        assertEquals(FiveGAddBack.COMPLETED, outcome.reason)
        assertEquals(hundred, outcome.plan!!.kept)
        assertTrue(outcome.verified)
        assertEquals(4, phone.watches)
        assertEquals(listOf(emptyList(), hundred), phone.written)
        assertEquals(listOf("baseline", "batch"), phone.records.map { it.getString("step") })
        val batch = phone.records[1]
        assertEquals("PASSED", batch.getString("verdict"))
        assertEquals(2, batch.getJSONArray("restarts").length())
        assertEquals("NR 41", batch.getJSONArray("restarts").getJSONObject(0).getJSONObject("serving").getString("sim1"))
        assertTrue("what a pass does not tell", "is not seen" in batch.getString("basis"))
        assertEquals(n41, outcome.baseline)
    }

    @Test
    fun aGroupTheModemCrashesOnIsLeftOutWithWhatWasKeptThen() {
        val phone = Phone(crash = { "n37+n200" in it })
        val outcome = FiveGAddBack.run(phone, hundred)
        val plan = outcome.plan!!
        assertEquals(FiveGAddBack.COMPLETED, outcome.reason)
        val out = plan.out.single()
        assertEquals("n37+n200", out.group)
        assertEquals(FiveGAddBack.Cause.CRASH, out.cause)
        assertTrue("what it failed with is kept on record", out.with.isNotEmpty() && out.with.all { it in plan.kept })
        assertEquals("tried again alone on the baseline, it crashed there too", FiveGAddBack.Verdict.FAILED, out.alone)
        assertEquals(99, plan.kept.size)
        // The last thing tried was the group alone: the build of what passed is written again and watched.
        assertEquals(plan.kept, phone.written.last())
        assertEquals("final", phone.records.last().getString("step"))
        assertTrue(outcome.verified)
        val failed = phone.records.first { it.getString("verdict") == "FAILED" }
        assertTrue(failed.getJSONArray("restarts").getJSONObject(0).getJSONArray("crashes").getString(0).contains("0x80 0x0 0x0"))
        assertEquals(failed.getJSONArray("kept").length() + failed.getJSONArray("batch").length(), failed.getJSONArray("applied").length())
    }

    /** A and B each run alone and crash together: one of them is left out, and trying it alone shows it is not at fault by itself. */
    @Test
    fun twoGroupsThatDoNotGoTogetherAreToldFromOneThatNeverRuns() {
        val a = "n10+n200"
        val b = "n60+n200"
        val phone = Phone(crash = { a in it && b in it })
        val plan = FiveGAddBack.run(phone, hundred).plan!!
        val out = plan.out.single()
        assertEquals(b, out.group)
        assertTrue("it failed in a build that held the other", a in out.with)
        assertEquals("alone it passed: the two do not go together, and which is at fault is not known", FiveGAddBack.Verdict.PASSED, out.alone)
        assertTrue(a in plan.kept && b !in plan.kept)
        val alone = phone.records.single { it.getString("step") == "alone" }
        assertEquals(0, alone.getJSONArray("kept").length())
        assertEquals(b, alone.getJSONArray("applied").getString(0))
    }

    @Test
    fun aGroupThatKeepsThePhoneOffItsBandFailsOnlyWhenTheKeptBuildComesBackToIt() {
        val bad = "n5+n200"
        val phone = Phone(astray = { bad in it })
        val plan = FiveGAddBack.run(phone, hundred).plan!!
        val out = plan.out.single()
        assertEquals(bad, out.group)
        assertEquals(FiveGAddBack.Cause.REGISTRATION, out.cause)
        assertTrue(FiveGAddBack.Phase.RECHECKING in phone.phases)
        val failed = phone.records.first { it.getString("verdict") == "FAILED" }
        assertEquals("two restarts off the band, then the kept build back on it", 3, failed.getJSONArray("restarts").length())
        assertTrue("came back to it right after" in failed.getString("basis"))
    }

    @Test
    fun whenTheKeptBuildIsOffItsBandTooNothingIsDecided() {
        // A group crashes, so the test goes on by halves; from the fifth restart on the phone is on n28 whatever it
        // holds: it was moved, or the network changed.
        var watch = 0
        val phone = Phone(crash = { "n37+n200" in it }, astray = { watch >= 5 }, unseen = { _, now -> false.also { watch = now } })
        val outcome = FiveGAddBack.run(phone, hundred)
        val plan = outcome.plan!!
        assertEquals("two trials in a row told nothing", outcome.reason)
        assertTrue("nothing is left out for it", plan.out.isEmpty())
        assertEquals("what passed before stays", 100, plan.kept.size + plan.undecided.size)
        assertTrue(phone.records.any { it.getString("verdict") == "INCONCLUSIVE" && "the conditions changed" in it.getString("basis") })
        assertFalse("the build left in place did not come back to the baseline", outcome.verified)
    }

    @Test
    fun aTrialThatCouldNotBeWatchedIsTriedOnceMoreAndCountsForNothing() {
        // The third restart (the first of the first batch) cannot be watched.
        val phone = Phone(unseen = { _, watch -> watch == 3 })
        val outcome = FiveGAddBack.run(phone, hundred)
        assertEquals(FiveGAddBack.COMPLETED, outcome.reason)
        assertEquals(hundred, outcome.plan!!.kept)
        assertEquals(listOf("baseline", "batch", "batch"), phone.records.map { it.getString("step") })
        assertEquals(listOf("PASSED", "INCONCLUSIVE", "PASSED"), phone.records.map { it.getString("verdict") })
        assertEquals("the modem did not come back", phone.records[1].getJSONArray("restarts").getJSONObject(0).getString("problem"))
    }

    @Test
    fun whenTheBaselineCrashesNothingIsTriedAndWhatWasThereGoesBack() {
        val phone = Phone(crash = { true })
        val outcome = FiveGAddBack.run(phone, hundred)
        assertEquals(FiveGAddBack.BASELINE_CRASHED, outcome.reason)
        assertNull(outcome.plan)
        assertFalse(outcome.verified)
        assertEquals(listOf<List<String>?>(emptyList(), null), phone.written)
        assertEquals(listOf("baseline", "restore"), phone.records.map { it.getString("step") })
        assertEquals("sha:before", phone.records.last().getString("sha256"))
        assertTrue(phone.records.last().isNull("applied"))
    }

    @Test
    fun withoutARegisteredSimOrASteadyOneThereIsNoBaseline() {
        val none = object : FiveGAddBack.Bench by Phone() {
            override fun watch() = FiveGAddBack.Seen(emptyList(), mapOf(0 to "", 1 to ""))
        }
        assertEquals(FiveGAddBack.BASELINE_UNSEEN, FiveGAddBack.run(none, hundred).reason)
        var watch = 0
        val phone = Phone()
        val unsteady = object : FiveGAddBack.Bench by phone {
            override fun watch() = FiveGAddBack.Seen(emptyList(), if (++watch == 1) mapOf(0 to "NR 41") else mapOf(0 to "NR 28"))
        }
        val outcome = FiveGAddBack.run(unsteady, hundred)
        assertEquals(FiveGAddBack.BASELINE_UNSEEN, outcome.reason)
        assertTrue("nothing to compare with" in phone.records[0].getString("basis"))
        assertEquals(listOf<List<String>?>(emptyList(), null), phone.written)
    }

    @Test
    fun stoppedByThePersonItLeavesWhatPassed() {
        val phone = Phone(crash = { "n37+n200" in it }, stopAfter = 3)
        val outcome = FiveGAddBack.run(phone, hundred)
        val plan = outcome.plan!!
        assertEquals("stopped by the person", outcome.reason)
        assertTrue(plan.undecided.isNotEmpty())
        assertEquals(plan.kept, phone.written.last())
        assertTrue("n37+n200" !in plan.kept)
        assertTrue(outcome.verified)
    }

    @Test
    fun aTestThatBrokeOffGoesOnFromWhatWasKeptAndEndsTheSame() {
        val crash = { now: Set<String> -> "n37+n200" in now || "n90+n200" in now }
        val whole = Phone(crash = crash).also { FiveGAddBack.run(it, hundred) }
        val phone = Phone(crash = crash, breakAt = 9)
        runCatching { FiveGAddBack.run(phone, hundred) }.also { assertTrue(it.isFailure) }
        assertTrue("the history so far is kept", phone.records.size >= 3)
        val again = Phone(crash = crash)
        again.records += phone.records
        val outcome = FiveGAddBack.run(again, hundred, phone.saved())
        assertEquals(FiveGAddBack.COMPLETED, outcome.reason)
        assertEquals(FiveGAddBack.Plan.parse(whole.plan!!)!!.kept, outcome.plan!!.kept)
        assertEquals(setOf("n37+n200", "n90+n200"), outcome.plan!!.out.map { it.group }.toSet())
        assertEquals((1..again.records.size).toList(), again.records.map { it.getInt("number") })
        // Ending one instead leaves the build of what had passed, written and watched.
        val ended = Phone(crash = crash)
        val end = FiveGAddBack.run(ended, hundred, phone.saved(), end = true)
        assertEquals("ended without going on", end.reason)
        assertEquals(listOf<List<String>?>(end.plan!!.kept), ended.written)
        assertTrue(end.verified)
    }

    @Test
    fun theHistoryIsJson() {
        val text = FiveGAddBack.Json.encode(linkedMapOf("a" to listOf(1, 2L, true, null), "b" to "q\"\\\n\u0001", "c" to mapOf("d" to 1.5)))
        assertEquals("""{"a":[1,2,true,null],"b":"q\"\\\n\u0001","c":{"d":1.5}}""", text)
        assertEquals("q\"\\\n\u0001", JSONObject(text).getString("b"))
    }

    /**
     * The OnePlus 13's 0542 with three of its donors and the built-in pack: the groups are what the whole build holds
     * over the one with fiveGNewBandsOnly, all of them given back are the whole build byte for byte, none is that
     * build, and holding some back is giving the others.
     */
    @Test
    fun theGroupsAreWhatNewBandsOnlyLeavesOutAndComeBackWhole() {
        val configured = System.getenv("RFCARD_FIXTURES").orEmpty().trim()
        assumeTrue("RFCARD_FIXTURES is not set; the rfcard fixture tests skip", configured.isNotEmpty())
        fun card(id: String) = File(configured, "mbn-all/rf_config_${id}_0_0.mbn").readBytes()
        val donors = listOf("0850", "0550", "0680").map { it to card(it) }
        val more = FiveGPack.parse(File("../app/src/main/assets/${FiveGPack.ASSET}").readText()).cards().toList()
        fun build(newBandsOnly: Boolean, whole: Collection<String> = emptyList(), held: Collection<String>? = null) = RfCardGenerator.generate(
            card("0542"), donors, null, ulCa = true, lowerMimo = true, endc = true, nrca = true,
            fiveGOnly = more, fiveGNewBandsOnly = newBandsOnly, fiveGWholeBands = FiveGAddBack.wholeBands(whole),
            fiveGHeldBands = held?.let(FiveGAddBack::wholeBands),
        ).also { assertTrue(it.rejections.toString(), it.accepted) }
        val whole = build(false)
        val kept = build(true)
        val groups = FiveGAddBack.groups(kept.raw!!, whole.raw!!)
        fun count(result: RfCardGenerator.Result) = (result.summary!!.endc?.endcAfter ?: 0) + (result.summary!!.nrca?.nrcaAfter ?: 0)
        assertTrue("${groups.size} groups", groups.size > 20)
        assertTrue("the groups hold at least what the whole build has more", groups.sumOf { it.records } >= count(whole) - count(kept))
        assertEquals(groups.size, groups.map { it.bands }.toSet().size)
        assertTrue(groups.all { it.names.isNotEmpty() && (it.endc == 0) != (it.nrca == 0) })
        assertArrayEquals("every group given back is the whole build", whole.efsRes, build(true, groups.map { it.bands }).efsRes)
        assertArrayEquals("none given back", kept.efsRes, build(true, emptyList()).efsRes)
        val some = groups.filterIndexed { i, _ -> i % 3 == 0 }
        val part = build(true, some.map { it.bands })
        assertTrue(count(part) in count(kept)..count(whole))
        val rest = groups.filterIndexed { i, _ -> i % 3 != 0 }.map { it.bands }
        assertEquals(rest, FiveGAddBack.groups(part.raw!!, whole.raw!!).map { it.bands })
        assertArrayEquals("holding the rest is giving the others back", part.efsRes, build(true, held = rest).efsRes)
        assertArrayEquals("holding nothing is the whole build", whole.efsRes, build(true, held = emptyList()).efsRes)
    }
}
