package com.efira.app.modem.qc.rfcard

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * The EN-DC step against the OnePlus 13's firmware: base card 0542, the twelve LTE targets with UL CA and lowered
 * MIMO, then EN-DC, with donor 0550 and 0850. The expected bytes and numbers are res_twca_routes.py --endc's output
 * (res_endc.py, 2026-12-16) in the fixture folder, never this port's. Fixtures as in [RfCardMbnTest].
 */
class RfCardEndcTest {

    private fun fixtures(): Path {
        val configured = (System.getProperty("EFIRA_RFCARD_FIXTURES") ?: System.getenv("EFIRA_RFCARD_FIXTURES"))
            .orEmpty().trim()
        assumeTrue("EFIRA_RFCARD_FIXTURES is not set; the rfcard fixture tests skip", configured.isNotEmpty())
        return Paths.get(configured)
    }

    private fun fixture(path: String): ByteArray = Files.readAllBytes(fixtures().resolve(path))

    private val all = RfCardGenerator.ORIGINAL_TARGETS + RfCardGenerator.B28_TARGETS

    private fun build(donor: ByteArray, endc: Boolean = true) =
        RfCardGenerator.generate(fixture("mbn/rf_config_0542_0_0.mbn"), donor, all, ulCa = true, lowerMimo = true, endc = endc)

    private fun donor0550() = fixture("mbn/rf_config_0550_0_0.mbn")
    private fun donor0850() = fixture("mbn-all/rf_config_0850_0_0.mbn")

    @Test
    fun endcIsOnInTheView() {
        assertTrue(RfCardGenerator.DEFAULT_ENDC)
    }

    private fun assertMatchesPython(result: RfCardGenerator.Result, efsFile: String, summaryFile: String, sha: String) {
        assertTrue("rejected: ${result.rejections}", result.accepted)
        assertArrayEquals("EFS res differs from res_twca_routes.py --endc", fixture(efsFile), result.efsRes!!)
        assertEquals(sha, sha256Hex(result.efsRes!!))
        val expected = JSONObject(String(fixture(summaryFile), Charsets.UTF_8))
        val summary = result.summary!!
        assertEquals(expected.getInt("raw_size"), summary.rawSize)
        assertEquals(expected.getInt("lte_after"), summary.lteAfter)
        val e = expected.getJSONObject("endc")
        val endc = summary.endc!!
        assertEquals(e.getInt("endc_before"), endc.endcBefore)
        assertEquals(e.getInt("endc_added"), endc.endcAdded)
        assertEquals(e.getInt("endc_after"), endc.endcAfter)
        assertEquals(e.getInt("lowered_records"), endc.loweredRecords)
        assertEquals(e.getInt("nr_band_groups_before"), endc.bandGroupsBefore)
        assertEquals(e.getInt("nr_band_groups_after"), endc.bandGroupsAfter)
        assertEquals(e.getInt("endc_properties_before"), endc.propertiesBefore)
        assertEquals(e.getInt("endc_properties_after"), endc.propertiesAfter)
        assertEquals(e.getInt("lte_resources_after_endc"), endc.lteResourcesAfter)
        assertEquals(e.getInt("nr_resources_before"), endc.nrResourcesBefore)
        assertEquals(e.getInt("nr_resources_after"), endc.nrResourcesAfter)
        assertEquals(e.getInt("descriptors_after_endc"), endc.descriptorsAfter)
        assertEquals(e.getInt("mappings_after_endc"), endc.mappingsAfter)
        val rows = e.getJSONObject("endc_route_rows_appended")
        assertEquals(rows.keys().asSequence().associate { it.toInt() to rows.getInt(it) }, endc.routeRowsAppended)
        val targets = e.getJSONObject("targets")
        assertEquals(targets.keys().asSequence().toSet(), endc.targets.keys)
        for (target in endc.targets.keys) {
            val want = targets.getJSONArray(target)
            val got = endc.targets.getValue(target)
            assertEquals(target, want.length(), got.size)
            for (i in got.indices) {
                val w = want.getJSONObject(i)
                val g = got[i]
                assertEquals("$target $i", w.getInt("donor_record_index"), g.donorRecordIndex)
                assertEquals("$target $i", w.getString("rrc_expression"), g.rrcExpression)
                assertEquals("$target $i", w.getInt("field"), g.field)
                assertEquals("$target $i", w.getInt("donor_row"), g.donorRow)
                assertEquals("$target $i", w.getInt("final_row"), g.finalRow)
                val lowered = w.getJSONArray("lowered_bands")
                assertEquals("$target $i", (0 until lowered.length()).map { lowered.getInt(it) }, g.loweredBands)
            }
        }
        val dropped = e.getJSONArray("dropped_records")
        assertEquals(dropped.length(), endc.dropped.size)
        for (i in 0 until dropped.length()) {
            val w = dropped.getJSONObject(i)
            assertEquals(w.getString("target"), endc.dropped[i].target)
            assertEquals(w.getInt("donor_record_index"), endc.dropped[i].donorRecordIndex)
            assertEquals(w.getString("reason"), endc.dropped[i].reason)
        }
    }

    @Test
    fun donor0550MatchesPython() = assertMatchesPython(
        build(donor0550()), "expected/0542_0_res_endc.dat", "expected/summary_endc.json",
        "4c1302fa896ab0b2f79d1c0205f00745fb440c3c29aea27d2c7231fe6a1efb34",
    )

    @Test
    fun donor0850MatchesPython() = assertMatchesPython(
        build(donor0850()), "expected/0542_0_res_endc_0850.dat", "expected/summary_endc_0850.json",
        "23f84ce026f00f0f6efe73dd11bda471d9d8e93e89095fe882f7732b1ec15b76",
    )

    @Test
    fun offLeavesTheLteBuildAsItWas() {
        // The lowered 0850 build that ran on the phone (2026-12-15 22:29).
        assertEquals("92cdf39b6cbc93dcd6949f96a0dde74f55b0abaa1f9c60cafff79fabbc81e06d", sha256Hex(build(donor0850(), endc = false).efsRes!!))
    }

    @Test
    fun everyEndcRowHasAsManyReceivePathsAsLayersAndB7StaysAtTwo() {
        // 0850 routes some "4RX" descriptors on two receive paths; 0542 never does, and B7 on 0542 has only the two
        // pairs [56, 59] and [55, 58]. Copying the descriptor with a translated 2-path resource would declare 4 layers
        // on two antennas, and stacking two B7 pairs would put two chains on the same antennas.
        for (donor in listOf(donor0550(), donor0850())) {
            val raw = build(donor).raw!!
            val card = RfCardEndc.Card(raw)
            for (number in listOf(100, 102, 104, 106)) {
                for (row in card.rows[number] ?: emptyList()) {
                    for (c in card.components(row)) {
                        val layers = 2 * ((c.descriptor.bytes[2].toInt() and 0xFF) shr 4)
                        val rx = (2 until 10 step 2).map { c.resources[0][it] }.filter { it != 255 }
                        assertEquals("field $number band ${c.band}", layers, rx.size)
                        if (c.tech == RfCardEndc.LTE_TECH && c.band == 7) {
                            assertTrue("B7 $rx", rx.toSet() == setOf(56, 59) || rx.toSet() == setOf(55, 58))
                        }
                    }
                }
            }
        }
    }

    /** The donors in the order [RfCardDonor] merges them on the OnePlus 13. */
    private val mergeOrder = listOf("0850", "0851", "0852", "0552", "0550", "0551", "0682", "0680", "0681")

    private fun merged() = RfCardGenerator.generate(
        fixture("mbn/rf_config_0542_0_0.mbn"), mergeOrder.map { it to fixture("mbn-all/rf_config_${it}_0_0.mbn") },
        all, ulCa = true, lowerMimo = true, endc = true,
    )

    @Test
    fun allDonorsTogetherMatchPython() {
        val result = merged()
        assertMatchesPython(
            result, "expected/0542_0_res_merged.dat", "expected/summary_merged.json",
            "d9f3f2d9a86b661887109822efdec9321dc7cfd86406d62ae84334e9c37477ba",
        )
        val summary = result.summary!!
        assertEquals(186, summary.lteAfter)
        assertEquals(238, summary.endc!!.endcAfter)
        assertEquals(mapOf("0850" to 40, "0552" to 11, "0680" to 3), summary.addedByDonor.filterValues { it > 0 })
        assertEquals(mapOf("0850" to 93, "0852" to 9, "0552" to 55, "0682" to 16, "0680" to 1), summary.endc!!.addedByDonor.filterValues { it > 0 })
        assertTrue(summary.endc!!.skippedDonors.isEmpty())
    }

    @Test
    fun theMergedBuildHoldsTheOneThatRanOnThePhoneUnchanged() {
        // Donor 0850 alone (EFS 23f84ce0…) ran on the phone: its records are all there, and each of its route rows is
        // still the first (and only) one for its descriptors.
        val ran = build(donor0850()).raw!!
        val all = merged().raw!!
        val records = rrcRecords(all)
        assertTrue(records.containsAll(rrcRecords(ran)))
        assertEquals("one sub-variant twice", records.size, records.map { lteExpression(it.bytes) }.distinct().size)
        fun rows(raw: ByteArray) = RfCardEndc.Card(raw).let { card ->
            card.rows.flatMap { (number, table) ->
                table.map { row -> card.components(row).let { c -> (number to c.map { it.descriptor }) to c.map { it.resources } } }
            }
        }
        val mergedRows = rows(all)
        assertEquals("two rows for the same descriptors", mergedRows.size, mergedRows.map { it.first }.distinct().size)
        val byDescriptors = mergedRows.toMap()
        for ((key, resources) in rows(ran)) assertEquals(resources, byDescriptors[key])
    }

    @Test
    fun aDonorRecordTakesTheBaseCardsUlQamIndex() {
        // 0542 writes 1 on a class A UL and 3 on class C; 0552 and 0680 write 2 and 5, which are their own indexes.
        val used = rrcRecords(merged().raw!!).flatMap { components(it.bytes) }.filter { it.ulClass != 0 }.map { it.ulClass to it.qam }.toSet()
        assertEquals(setOf(1 to 1, 3 to 3), used)
    }
}
