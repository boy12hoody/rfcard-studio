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
        "693e46ae0beffa70c5396e26f842ca7f57fbd79451ba52b7666134048a980801",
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
}
