package im.hiroki.rfcardstudio.rfcard

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * SM8650 legacy cards ([RfCardLegacy]) on the PJD110 firmware (OnePlus 12, PJD110_11.F.57_2570_202608111410): the
 * folder `modem_pr/so/` of its modem.img, 34 cards, named by RFCARD_LEGACY. Skipped when it is not set:
 *
 *     RFCARD_LEGACY=~/.cache/rfcard-studio/firmware/PJD110/PJD110_11.F.57_2570_202608111410/modem/image/modem_pr/so \
 *       ./gradlew :app:testDebugUnitTest --tests '*RfCardLegacyTest*'
 *
 * The reference build is legacy_lte_ca.py merge 511_0_0.mbn 516_0_0.mbn --targets 7A-3A-1A 28A-3A --lower-mimo
 * (qcom-rfcard-efs-override 5ea4fd8): 84 → 93 LTE CA, bg_infos 205 → 206, SHA-256 [SAMPLE_SHA256].
 */
class RfCardLegacyTest {

    private fun folder(): File {
        val root = System.getenv("RFCARD_LEGACY").orEmpty().trim()
        assumeTrue("RFCARD_LEGACY is not set; the legacy card tests skip", root.isNotEmpty())
        return File(root)
    }

    private fun cards(dir: File): Map<String, ByteArray> =
        dir.listFiles().orEmpty().mapNotNull { f -> RfCardLegacy.cardOf(f.name)?.let { it to f.readBytes() } }.toMap().toSortedMap()

    @Test
    fun the511And516SampleIsByteForByteThePythonOne() {
        val dir = folder()
        val base = RfCardLegacy.Card(File(dir, "511_0_0.mbn").readBytes())
        val donor = RfCardLegacy.Card(File(dir, "516_0_0.mbn").readBytes())
        assertEquals("rfc_hwid511_sm8650_oplus_aa545_cn_t0_ag", base.name)
        assertEquals(84, base.count)
        assertEquals(205, base.bgCount)
        assertEquals(1215, donor.count)
        assertEquals(537, donor.bgCount)
        assertTrue(base.hashesValid())

        val build = RfCardLegacy.merge("511_0_0", base, listOf("516_0_0" to donor), listOf("7A-3A-1A", "28A-3A"), lowerMimo = true)
        build.checks.forEach { println("${if (it.passed) "ok  " else "FAIL"} ${it.name}: ${it.detail}") }
        assertNull(build.rejection)
        assertTrue(build.accepted)
        assertEquals(93, build.lteAfter)
        assertEquals(206, build.bgAfter)
        assertEquals(List(6) { "7A-3A-1A" } + List(3) { "28A-3A" }, build.addedKeys)
        val added = build.rows.filter { it.status == RfCardLegacy.Status.ADDED }
        assertEquals(List(6) { listOf(7) } + List(3) { emptyList<Int>() }, added.map { it.loweredBands })
        assertEquals(listOf(0, 0, 0, 0, 0, 0, 0, 0, 1), added.map { it.descriptorsAdded })
        assertEquals(397_400, build.output!!.size)
        assertEquals(SAMPLE_SHA256, build.outputSha256)
        val layout = build.layout!!
        assertEquals(0x5D480L, layout.lte!!.va)
        assertEquals(0x5F480, layout.lte.offset)
        assertEquals(4650, layout.lte.table.size)
        assertEquals(0x5E6B0L, layout.bg!!.va)
        assertEquals(0x606B0, layout.bg.offset)
        assertEquals(2472, layout.bg.table.size)
        assertEquals(208_984L, layout.newSize)

        // The 93 records read back from the output, the 9 new ones at the end in donor order.
        val back = RfCardLegacy.Card(build.output)
        assertEquals(93, back.count)
        assertTrue(back.hashesValid())
        for (i in 0 until 84) assertArrayEquals(base.records[i], back.records[i])
        // B7 lowered from 4RX ([3]) to 2RX ([2]) to fit the base card's B7 descriptor.
        assertEquals("B7A[2];A[1]+B3A[3];A[1]+B1A[3]", RfCardLegacy.expression(back.records[84]))

        val sample = File(System.getProperty("user.home"), ".cache/rfcard-studio/legacy-lte/ready/511_0_0.mbn")
        if (sample.isFile) assertArrayEquals(sample.readBytes(), build.output)
    }

    @Test
    fun everyCardRebuildsUnchanged() {
        val all = cards(folder())
        assertEquals(34, all.size)
        for ((id, bytes) in all) {
            val card = RfCardLegacy.Card(bytes)
            assertTrue("$id names ${card.name}", RfCardLegacy.CHIP in card.name)
            assertTrue("$id hashes", card.hashesValid())
            assertArrayEquals("$id no-op rebuild", bytes, card.rebuild(card.records, card.bgDescriptors).blob)
            assertNull(card.rebuild(card.records).layout)
        }
    }

    @Test
    fun aRecordThatGrowsBothArraysPassesEveryCheck() {
        // Every donor record the base lacks (--all-missing --lower-mimo), the merged build of the view.
        val dir = folder()
        val choice = RfCardLegacy.choose("511_0_0", cards(dir), lowerMimo = true)
        assertTrue(choice.unreadable.toString(), choice.unreadable.isEmpty())
        val best = choice.best!!
        println("best ${best.donors} LTE ${best.lteBefore}→${best.lteAfter} bg ${best.bgBefore}→${best.bgAfter} skipped ${best.skipped}")
        assertTrue(best.accepted)
        val merged = choice.merged!!
        println("merged ${merged.donors.size} donors LTE ${merged.lteBefore}→${merged.lteAfter} bg ${merged.bgBefore}→${merged.bgAfter}")
        merged.checks.forEach { println("${if (it.passed) "ok  " else "FAIL"} ${it.name}: ${it.detail}") }
        assertTrue(merged.accepted)
        assertTrue(merged.lteAfter >= best.lteAfter)
        assertTrue(merged.bgAfter > merged.bgBefore)
    }

    @Test
    fun aCorruptedHashIsCaught() {
        val dir = folder()
        val base = RfCardLegacy.Card(File(dir, "511_0_0.mbn").readBytes())
        val donor = RfCardLegacy.Card(File(dir, "516_0_0.mbn").readBytes())
        val build = RfCardLegacy.merge("511_0_0", base, listOf("516_0_0" to donor), listOf("28A-3A"), lowerMimo = true)
        val broken = build.output!!.copyOf()
        broken[broken.size - 1] = (broken[broken.size - 1] + 1).toByte()
        assertTrue(!RfCardLegacy.Card(broken).hashesValid())
        val checks = RfCardLegacy.verify(base, RfCardLegacy.Rebuilt(broken, build.layout), base.records, base.bgDescriptors, emptyList())
        assertTrue(checks.first { it.name == "hashes" }.let { !it.passed })
    }

    @Test
    fun namesAndTargets() {
        assertEquals("511_0_0", RfCardLegacy.cardOf("/vendor/firmware_mnt/image/modem_pr/so/511_0_0.mbn"))
        assertEquals("520_1_0", RfCardLegacy.cardOf("520_1_0.mbn"))
        assertNull(RfCardLegacy.cardOf("rf_config_0542_0_0.mbn"))
        assertNull(RfCardLegacy.cardOf("libfoo.so"))
        assertEquals("511_0_0", RfCardLegacy.defaultCard(511))
        assertEquals("7A-3A-1A", RfCardLegacy.normalizeTarget("B7A+B3A+B1A"))
    }

    @Test
    fun aPhoneListingKeepsOnlyCardsInSo() {
        val listing = """
            /vendor/firmware_mnt/image/modem_pr/so/511_0_0.mbn
            /vendor/firmware_mnt/image/modem_pr/so/520_1_0.mbn
            /vendor/firmware_mnt/image/modem_pr/so/libfoo.so
            /vendor/firmware_mnt/image/modem_pr/other/600_0_0.mbn
            /vendor/firmware_mnt/image/modem_pr/mcfg/configs/mcfg_ddr/rf/rf_config_0542_0_0.mbn
        """.trimIndent()
        assertEquals(
            mapOf(
                "511_0_0" to "/vendor/firmware_mnt/image/modem_pr/so/511_0_0.mbn",
                "520_1_0" to "/vendor/firmware_mnt/image/modem_pr/so/520_1_0.mbn",
            ),
            RfCardPhone.parseLegacyListing(listing),
        )
    }

    companion object {
        const val SAMPLE_SHA256 = "55c32afe144a3972a1e0e76c9f1beeaff644cffa9676479cbd872050305167cf"
    }
}
