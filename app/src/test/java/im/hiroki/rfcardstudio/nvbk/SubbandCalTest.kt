package im.hiroki.rfcardstudio.nvbk

import im.hiroki.rfcardstudio.rfcard.RfCardInspect
import im.hiroki.rfcardstudio.rfcard.RfCardMbn
import im.hiroki.rfcardstudio.rfcard.RfCardSubband
import im.hiroki.rfcardstudio.rfcard.RfCardZlib
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The sub-band twins against the Python tools' outputs for one phone (qcom-rfcard-efs-override res_subband.py,
 * rfnv_twin_cal.py, oem_nvbk_patch.py; docs/findings.md 2026-12-16/17), which ran on that phone without a crash.
 * The fixtures are the phone's own NV backups and factory calibration, so they are never in the repo: RFCARD_SUBBAND
 * names a folder with
 *   rf_config_0542_0_0.mbn, rf_config_0543_0_0.mbn   base and donor cards: the same board
 *   rf_config_0850_0_0.mbn                   another board, which splits B28 too
 *   res-in.dat            a res (EFS layout) the sub-bands go on
 *   rfnv-stock/000NNNNN   EFS /nv/item_files/rfnv, stock
 *   rfnv-twin/000NNNNN    rfnv_twin_cal.py's outputs
 *   dynamic.img, static.img                   oplusdycnvbk, and the static image the modem reads (RF id 3 here)
 *   expected/cmn-0543.dat, res-0543.dat, dynamic.img, static.img
 *   expected/static-b28.img                  static.img with --lift-band 28 too: what the app builds
 *   no28b.tsv             res_subband.py --keep-28a [--b20-port | --28a-port] for the China cards (see [boardsWithoutA28bPart])
 *   parity.tsv            res_subband.py's results for every pair of cards of some firmwares (see [everyPairMatchesResSubband])
 */
class SubbandCalTest {
    private fun root(): File {
        val configured = (System.getProperty("RFCARD_SUBBAND") ?: System.getenv("RFCARD_SUBBAND")).orEmpty().trim()
        assumeTrue("RFCARD_SUBBAND is not set; the sub-band fixture tests skip", configured.isNotEmpty())
        return File(configured)
    }

    private fun file(path: String) = File(root(), path).readBytes()

    private fun dats(card: String) = RfCardMbn.rfcardDats(file("rf_config_${card}_0_0.mbn"))
    private fun raw(dat: RfCardMbn.Dat) = RfCardZlib.decompress(dat.efs, 5)

    private fun subbandCmn(): RfCardSubband.Cmn {
        val base = dats("0542").first { it.name.endsWith("_cmn.dat") }
        val donor = dats("0543").first { it.name.endsWith("_cmn.dat") }
        return RfCardSubband.cmn(raw(base), raw(donor), base.mbn[1].toInt() and 0xFF)
    }

    private val twins = mapOf(73 to 218, 74 to 219, 77 to 220, 79 to 221)

    private fun folder(name: String) = File(root(), name).listFiles()!!.filter { it.name.matches(Regex("000\\d{5}")) }
        .sortedBy { it.name }.associate { it.name.toInt() to it.readBytes() }

    @Test
    fun cmnMatchesResSubband() {
        val cmn = subbandCmn()
        assertEquals(twins, cmn.twins)
        assertEquals(RfCardSubband.SUPPORTED, cmn.split.keys)
        assertArrayEquals(file("expected/cmn-0543.dat"), cmn.efs)
        assertEquals(listOf(73, 74, 77, 79), cmn.report.map { it.donor })
        assertTrue(cmn.report.all { it.sameChain })
    }

    @Test
    fun resMatchesResSubband() {
        val cmn = subbandCmn()
        val donorRes = raw(dats("0543").first { it.name.endsWith("_res.dat") })
        val out = RfCardSubband.resEfs(file("res-in.dat"), donorRes, cmn)
        assertArrayEquals(file("expected/res-0543.dat"), out)
        // The route side still reads.
        RfCardInspect.contents(out)
        // On the card's own RES too (findings: n28 12 + 2 records -> 24 + 4, B28 left as it is).
        val stock = dats("0542").first { it.name.endsWith("_res.dat") }
        val own = RfCardSubband.res(raw(stock), donorRes, cmn)
        // and 57 bytes in n28's count entry: fields 8 and 9 on its seven list elements, and larger numbers.
        assertEquals(raw(stock).size + 14 * 104 + 57, own.size)
    }

    /** Every card of the phone's firmware (RFCARD_FIXTURES/mbn-all): 0542 takes the split of 0543, its own board with it. */
    @Test
    fun pickDonorSkipsCardsWhoseResRefuses() {
        val fixtures = (System.getProperty("RFCARD_FIXTURES") ?: System.getenv("RFCARD_FIXTURES")).orEmpty().trim()
        assumeTrue("RFCARD_FIXTURES is not set", fixtures.isNotEmpty())
        val cards = File(fixtures, "mbn-all").listFiles()!!.mapNotNull { f ->
            Regex("rf_config_(\\d{4})_0_0\\.mbn").matchEntire(f.name)?.let { it.groupValues[1] to f.readBytes() }
        }.toMap()
        assertTrue(cards.size > 20)
        val source = RfCardSubband.pickDonor("0542", cards)!!
        // 0541 gives the same files as 0543 and is less like the whole card; every other card is another board (0850's B28
        // amplifier is on another bus).
        assertEquals("0543", source.donor)
        assertTrue(source.sameFrontEnd)
        assertArrayEquals(file("expected/cmn-0543.dat"), source.cmn.efs)
        assertArrayEquals(file("expected/res-0543.dat"), RfCardSubband.resEfs(file("res-in.dat"), source.donorResRaw, source.cmn))
    }

    /**
     * Every card without a B28 / n28 split against every card with one, as res_subband.py does it: the same refusals and the
     * same files. The OnePlus 15's China cards (0301-0305) take the India ones' split (0306-0308), whose chains number the
     * same devices otherwise.
     */
    @Test
    fun everyPairMatchesResSubband() {
        val rows = File(root(), "parity.tsv").readLines().filter { it.isNotEmpty() && !it.startsWith("#") }.map { it.split('\t') }
        assertTrue(rows.size > 900)
        var built = 0
        for ((folder, ofFolder) in rows.groupBy { it[0] }) {
            val cards = File(folder).listFiles()!!.mapNotNull { f ->
                Regex("rf_config_(\\d{4})_0_0\\.mbn").matchEntire(f.name)?.let { it.groupValues[1] to f.readBytes() }
            }.toMap()
            for ((base, ofBase) in ofFolder.groupBy { it[1] }) {
                val tries = RfCardSubband.tryDonors(base, cards)
                val stock = RfCardZlib.decompress(RfCardMbn.rfcardDats(cards.getValue(base)).first { it.name.endsWith("_res.dat") }.efs, 5)
                for (row in ofBase) {
                    val source = tries.getValue(row[2]).getOrNull()
                    val name = "$base <- ${row[2]}"
                    if (row[3] == "refused") {
                        assertNull(name, source)
                        continue
                    }
                    assertNotNull("$name: ${tries.getValue(row[2]).exceptionOrNull()}", source)
                    assertEquals(name, row[3].toInt(), source!!.sharedPaths)
                    assertEquals(name, row[4].toInt(), source.cmn.report.count { it.sameChain })
                    assertEquals("$name cmn", row[5], OemNvbk.hex(OemNvbk.sha256(source.cmn.efs)))
                    val res = RfCardSubband.efsOf(RfCardSubband.res(stock, source.donorResRaw, source.cmn))
                    assertEquals("$name res", row[6], OemNvbk.hex(OemNvbk.sha256(res)))
                    built++
                }
                val pick = RfCardSubband.choose(base, tries)
                val donor = pick?.takeIf { it.sameFrontEnd }?.donor
                val expected = mapOf("0540" to "0543", "0542" to "0543", "0840" to "0850", "0841" to "0850", "0842" to "0850", "0843" to "0850").takeIf { "0542" in cards }
                    ?: mapOf("0301" to "0308", "0302" to "0308", "0303" to "0308", "0304" to "0308", "0305" to "0308").takeIf { "0305" in cards }
                    ?: mapOf("0350" to "0352", "0355" to "0352")
                assertEquals("$folder $base", expected[base], donor)
            }
        }
        assertTrue("$built", built > 100)
    }

    /**
     * The China cards as the app writes them: Far EasTone's 9435 (5 MHz) on 28A, as without the split, and Taiwan Mobile's
     * 9560 (20 MHz) on 28B: through 28A's own part on the OnePlus 13, receiving through B20's port on the OnePlus 15.
     * The same files as res_subband.py's. The paths of 28A, which carry 9435, keep their chains.
     */
    @Test
    fun boardsWithoutA28bPart() {
        val rows = File(root(), "no28b.tsv").readLines().filter { it.isNotEmpty() && !it.startsWith("#") }.map { it.split('\t') }
        assertEquals(listOf("0301", "0302", "0303", "0304", "0305", "0350", "0355", "0540", "0542"), rows.map { it[1] }.sorted())
        for ((folder, base, donor, port, sha) in rows) {
            val cards = File(folder).listFiles()!!.mapNotNull { f ->
                Regex("rf_config_(\\d{4})_0_0\\.mbn").matchEntire(f.name)?.let { it.groupValues[1] to f.readBytes() }
            }.toMap()
            val stock = RfCardSubband.pickDonor(base, cards)!!
            assertEquals(base, donor, stock.donor)
            val source = stock.without28bPart(mapOf("0" to RfCardSubband.UpperPort.DONOR, "1" to RfCardSubband.UpperPort.B20, "28a" to RfCardSubband.UpperPort.LOWER).getValue(port))
            assertEquals("$base cmn", sha, OemNvbk.hex(OemNvbk.sha256(source.cmn.efs)))
            assertEquals(stock.cmn.twins, RfCardSubband.twinsOf(source.cmn.raw))
            val before = RfCardSubband.chainsOf(stock.cmn.raw)
            val after = RfCardSubband.chainsOf(source.cmn.raw)
            val changed = before.keys.filter { !before.getValue(it).contentEquals(after.getValue(it)) }.toSet()
            assertTrue("$base $changed", stock.cmn.twins.values.containsAll(changed))
            if (port == "28a") for ((path, twin) in stock.cmn.twins) if (twin in changed) assertArrayEquals("$base $twin", after.getValue(path), after.getValue(twin))
            for (uplink in listOf(0, 18000)) {
                fun half(cmn: RfCardSubband.Cmn, earfcn: Int, width: Int) = RfCardSubband.halfOf(cmn.raw, earfcn + uplink, width)
                assertEquals(1, half(stock.cmn, 9435, 2))
                // The lowest index too: what the modem may go by before it knows the bandwidth.
                for ((earfcn, width, expected) in listOf(Triple(9310, 5, 0), Triple(9435, 2, 0), Triple(9560, 5, 1), Triple(9435, 0, 0), Triple(9560, 0, 1))) {
                    assertEquals("$base $earfcn [$width] +$uplink", expected, half(source.cmn, earfcn, width))
                }
            }
        }
    }

    @Test
    fun donorSplitOnlyForB28AndN28() {
        assertNotNull(RfCardSubband.donorSplit(raw(dats("0850").first { it.name.endsWith("_cmn.dat") })))
        assertNull(RfCardSubband.donorSplit(raw(dats("0542").first { it.name.endsWith("_cmn.dat") })))
    }

    @Test
    fun twinCalibrationMatchesRfnvTwinCal() {
        val built = RfnvTwinCal.build(folder("rfnv-stock"), twins)
        val python = folder("rfnv-twin")
        assertEquals(python.keys, built.keys)
        var sameBytes = 0
        for ((item, bytes) in built) {
            val expected = python.getValue(item)
            val a = RfnvTwinCal.read(bytes)!!
            val b = RfnvTwinCal.read(expected)!!
            assertEquals("item $item node count", b.size, a.size)
            assertTrue("item $item nodes", a.zip(b).all { (x, y) -> x.id == y.id && x.same(y) })
            assertArrayEquals("item $item header", expected.copyOfRange(0, 8), bytes.copyOfRange(0, 8))
            if (bytes.contentEquals(expected)) sameBytes++
        }
        println("rfnv twin files byte-identical to Python's zlib: $sameBytes / ${built.size}")
    }

    @Test
    fun backupsHoldTheStockCalibration() {
        val stock = folder("rfnv-stock")
        val dynamic = OemNvbk.rfnvItems(file("dynamic.img"), null)
        assertEquals(setOf(29618, 29620, 29622, 30006, 30008, 30010, 30016), dynamic.keys intersect folder("rfnv-twin").keys)
        for ((item, data) in dynamic) if (item in stock) assertArrayEquals("dynamic $item", stock.getValue(item), data)
        val static = file("static.img")
        val dynamicImage = file("dynamic.img")
        assertEquals(3, SubbandCal.staticRfid(static, dynamicImage, stock))
        assertEquals(setOf(29619, 29621, 29623, 29624, 29653, 29654, 30007, 30009, 30011), SubbandCal.staticItems(static, dynamicImage, 3).keys)
        // With the twin calibration in EFS (the module running) no variant matches the stock files any more, but RF 3
        // matches once the twins are added to it.
        assertNull(SubbandCal.staticRfid(static, dynamicImage, stock + folder("rfnv-twin")))
        assertEquals(3, SubbandCal.staticRfid(static, dynamicImage, stock + folder("rfnv-twin"), twins))
        // A file that is neither fails.
        val broken = stock + folder("rfnv-twin") + (30007 to stock.getValue(30009))
        assertNull(SubbandCal.staticRfid(static, dynamicImage, broken, twins))
    }

    @Test
    fun patchedBackupsMatchOemNvbkPatch() {
        val python = folder("rfnv-twin")
        val dynamic = file("dynamic.img")
        val static = file("static.img")
        fun changes(image: ByteArray, rfid: Int?) = OemNvbk.rfnvItems(image, rfid).filterKeys { it in python }
            .mapValues { it.value to python.getValue(it.key) }
        assertArrayEquals(file("expected/dynamic.img"), OemNvbk.patch(dynamic, changes(dynamic, null)))
        val staticChanges = SubbandCal.staticItems(static, dynamic, 3).filterKeys { it in python }.mapValues { it.value to python.getValue(it.key) }
        assertEquals(setOf(29623, 30007, 30011), staticChanges.keys)
        assertArrayEquals(file("expected/static.img"), OemNvbk.patch(static, staticChanges, 3))
        // The stock files patched back in give the images back.
        val stock = folder("rfnv-stock")
        val back = OemNvbk.rfnvItems(dynamic, null).filterKeys { it in python }.mapValues { it.value to stock.getValue(it.key) }
        assertArrayEquals(dynamic, OemNvbk.patch(dynamic, back))
    }

    @Test
    fun planBuildsWhatTheModemRestored() {
        val plan = SubbandCal.plan(file("dynamic.img"), file("static.img"), 3, twins)
        val python = folder("rfnv-twin")
        assertEquals(python.keys, plan.files.keys)
        assertEquals(setOf(29618, 29620, 29622, 30006, 30008, 30010, 30016), plan.dynamicItems)
        // What the patched images restore reads as the Python files (the bytes may differ by zlib build).
        val restored = OemNvbk.rfnvItems(plan.static!!, 3) + OemNvbk.rfnvItems(plan.dynamic!!, null) // dynamic wins
        for ((item, expected) in python) {
            val a = RfnvTwinCal.read(restored.getValue(item))!!
            val b = RfnvTwinCal.read(expected)!!
            assertTrue("item $item", a.size == b.size && a.zip(b).all { (x, y) -> x.id == y.id && x.same(y) })
        }
        // Other variants of the static image are untouched.
        for (rfid in listOf(0xFF, 1, 2)) {
            val before = OemNvbk.subFiles(file("static.img")).filter { it.rfid == rfid }.map { it.raw.toList() }
            val after = OemNvbk.subFiles(plan.static).filter { it.rfid == rfid }.map { it.raw.toList() }
            assertEquals("rfid $rfid", before, after)
        }
    }

    /** fix-signal-oneplus13's static image limits B28 to sub-band A in RF 2 and 3; only the phone's variant is changed. */
    @Test
    fun liftsTheB28Limit() {
        val static = file("static.img")
        val limit = BandRange.Entry(28, 9210, 9510)
        assertEquals(listOf(limit), BandRange.limits(static, setOf(3, 0xFF)))
        assertNull(BandRange.lift(static, setOf(1, 0xFF)))
        assertNull(BandRange.lift(file("dynamic.img"), setOf(3, 0xFF)))
        assertArrayEquals(file("expected/static-b28.img"), BandRange.lift(file("expected/static.img"), setOf(3, 0xFF)))
        val lifted = BandRange.lift(static, setOf(3, 0xFF))!!
        assertEquals(emptyList<BandRange.Entry>(), BandRange.limits(lifted, setOf(3, 0xFF)))
        assertEquals(listOf(limit), BandRange.limits(lifted, setOf(2)))
        // Nothing is left to lift, and the calibration is as it was.
        assertNull(BandRange.lift(lifted, setOf(3, 0xFF)))
        for ((item, data) in OemNvbk.rfnvItems(static, 3)) assertArrayEquals("$item", data, OemNvbk.rfnvItems(lifted, 3).getValue(item))
    }

    private fun efs(folder: String): (Int) -> ByteArray? = { item -> File(root(), "$folder/%08d".format(item)).takeIf { it.exists() }?.readBytes() }

    private fun checkInputs(
        card: String, cards: List<String>, dynamic: ByteArray = file("dynamic.img"), static: ByteArray? = file("static.img"), efs: (Int) -> ByteArray? = efs("rfnv-stock"),
    ) = SubbandCheck.Inputs(
        phone = mapOf("model" to "test"),
        card = card,
        cards = cards.associateWith { file("rf_config_${it}_0_0.mbn") },
        ksud = true,
        dynamic = SubbandCheck.Image("dyn", dynamic, null),
        static = static?.let { SubbandCheck.Image("sta", it, null) },
        efs = efs,
    )

    /** With nothing about the phone given but its files, the check builds what ran on it, before and after the module. */
    @Test
    fun checkBuildsWhatRanOnThePhone() {
        val stock = efs("rfnv-stock")
        val twinned = efs("rfnv-twin") // the ten changed files only
        for (state in listOf(stock, { item -> twinned(item) ?: stock(item) })) {
            val report = SubbandCheck.inspect(checkInputs("0542", listOf("0542", "0543", "0850"), efs = state))
            assertEquals("${report.blockers}", SubbandCheck.Verdict.READY, report.verdict)
            assertEquals("0543", report.source!!.donor)
            assertEquals(3, report.plan!!.rfid)
            assertArrayEquals(file("expected/dynamic.img"), report.plan.dynamic)
            assertArrayEquals(file("expected/static-b28.img"), report.plan.static)
            assertEquals(BandRange.Entry(28, 9210, 9510), report.plan.lifted)
            assertEquals(setOf(29618, 29620, 29622, 29623, 30006, 30007, 30008, 30010, 30011, 30016), report.plan.files.keys)
        }
    }

    @Test
    fun checkSaysWhatStopsIt() {
        fun blockers(inputs: SubbandCheck.Inputs) = SubbandCheck.inspect(inputs).also { assertEquals(SubbandCheck.Verdict.BLOCKED, it.verdict); assertNull(it.plan) }.blockers
        val cards = listOf("0542", "0543")
        assertEquals(listOf("no other card's B28 / n28 split fits card 0542"), blockers(checkInputs("0542", listOf("0542"))))
        assertEquals(listOf("no other card's B28 / n28 split fits card 0542"), blockers(checkInputs("0542", listOf("0542", "0850"))))
        assertEquals(
            listOf("no KernelSU (/data/adb/ksud)", "dynamic NV backup (oplusdycnvbk): no partition"),
            blockers(checkInputs("0542", cards).let { SubbandCheck.Inputs(it.phone, it.card, it.cards, false, null, null, it.efs) }),
        )
        // EFS holds something the backups do not: the modem does not restore from them, or not from this variant.
        val stock = efs("rfnv-stock")
        val other = blockers(checkInputs("0542", cards, efs = { item -> if (item == 29620) stock(29618) else stock(item) }))
        assertEquals(listOf("EFS does not hold the dynamic backup's [29620]: the modem may not restore from it"), other)
        assertTrue(blockers(checkInputs("0542", cards, efs = { item -> if (item == 29619) null else stock(item) })).single().startsWith("the calibration in EFS is not that of one"))
        // Without the static backup no file calibrates path 79 for what static alone holds, but every path is still covered.
        assertEquals(SubbandCheck.Verdict.READY, SubbandCheck.inspect(checkInputs("0542", cards, static = null)).verdict)
        // A card that splits B28 and n28 itself needs nothing.
        assertEquals(SubbandCheck.Verdict.NOT_NEEDED, SubbandCheck.inspect(checkInputs("0850", listOf("0542", "0850"))).verdict)
    }

    /** The report is for sending: it must not carry calibration, images, or a hash that tells one phone's from another's. */
    @Test
    fun reportHoldsNoCalibration() {
        val leaves = mutableListOf<Any?>()
        fun walk(value: Any?) {
            when (value) {
                is Map<*, *> -> value.values.forEach(::walk)
                is Collection<*> -> value.forEach(::walk)
                else -> leaves += value
            }
        }
        walk(SubbandCheck.inspect(checkInputs("0542", listOf("0542", "0543", "0850"))).data)
        assertTrue(leaves.all { it == null || it is String || it is Int || it is Boolean })
        assertTrue(leaves.filterIsInstance<String>().none { Regex("[0-9a-f]{32,}").containsMatchIn(it) })
    }
}
