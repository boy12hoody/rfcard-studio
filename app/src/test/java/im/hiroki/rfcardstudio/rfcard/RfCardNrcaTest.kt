package im.hiroki.rfcardstudio.rfcard

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * The NR-CA (SA) step against the OnePlus 13's firmware: base card 0542, the twelve LTE targets with UL CA and lowered
 * MIMO, EN-DC, then NR-CA of the Taiwan NR bands, with donor 0850 and with the nine donors merged. The expected bytes
 * and numbers are res_twca_routes.py --endc --nrca's output (res_nrca.py, 2026-12-17) in the fixture folder, never
 * this port's. Fixtures as in [RfCardMbnTest].
 */
class RfCardNrcaTest {

    private fun fixtures(): Path {
        val configured = (System.getProperty("RFCARD_FIXTURES") ?: System.getenv("RFCARD_FIXTURES")).orEmpty().trim()
        assumeTrue("RFCARD_FIXTURES is not set; the rfcard fixture tests skip", configured.isNotEmpty())
        return Paths.get(configured)
    }

    private fun fixture(path: String): ByteArray = Files.readAllBytes(fixtures().resolve(path))

    private val all = RfCardGenerator.ORIGINAL_TARGETS + RfCardGenerator.B28_TARGETS
    private val mergeOrder = listOf("0850", "0851", "0852", "0552", "0550", "0551", "0682", "0680", "0681")

    private fun base() = fixture("mbn/rf_config_0542_0_0.mbn")

    private fun build(donors: List<String>, nrca: Boolean = true) = RfCardGenerator.generate(
        base(), donors.map { it to fixture("mbn-all/rf_config_${it}_0_0.mbn") }, all, ulCa = true, lowerMimo = true, endc = true, nrca = nrca,
    ).also {
        assertNoFailedEndc(it)
        assertNoFailedNrca(it)
    }

    private fun assertMatchesPython(result: RfCardGenerator.Result, efsFile: String, summaryFile: String) {
        assertTrue("rejected: ${result.rejections}", result.accepted)
        assertArrayEquals("EFS res differs from res_twca_routes.py --endc --nrca", fixture(efsFile), result.efsRes!!)
        val expected = JSONObject(String(fixture(summaryFile), Charsets.UTF_8))
        assertEquals(expected.getString("efs_sha256"), sha256Hex(result.efsRes!!))
        val e = expected.getJSONObject("nrca")
        val nrca = result.summary!!.nrca!!
        assertEquals(e.getInt("nrca_before"), nrca.nrcaBefore)
        assertEquals(e.getInt("nrca_added"), nrca.nrcaAdded)
        assertEquals(e.getInt("nrca_after"), nrca.nrcaAfter)
        assertEquals(e.getInt("nr_band_groups_after"), nrca.bandGroupsAfter)
        assertEquals(e.getInt("nrca_properties_after"), nrca.propertiesAfter)
        assertEquals(e.getInt("nr_resources_after"), nrca.nrResourcesAfter)
        assertEquals(e.getInt("nr_contiguous_lists_after"), nrca.contiguousListsAfter)
        assertEquals(e.getInt("descriptors_after_nrca"), nrca.descriptorsAfter)
        assertEquals(e.getInt("mappings_after_nrca"), nrca.mappingsAfter)
        val rows = e.getJSONObject("nrca_route_rows_appended")
        assertEquals(rows.keys().asSequence().associate { it.toInt() to rows.getInt(it) }, nrca.routeRowsAppended)
        val targets = e.getJSONObject("targets")
        assertEquals(targets.keys().asSequence().toSet(), nrca.targets.keys)
        for (target in nrca.targets.keys) {
            val want = targets.getJSONArray(target)
            val got = nrca.targets.getValue(target)
            assertEquals(target, want.length(), got.size)
            for (i in got.indices) {
                val w = want.getJSONObject(i)
                assertEquals("$target $i", w.getInt("donor_record_index"), got[i].donorRecordIndex)
                assertEquals("$target $i", w.getString("rrc_expression"), got[i].rrcExpression)
                val wr = w.getJSONArray("rows")
                assertEquals("$target $i", wr.length(), got[i].rows.size)
                for (j in got[i].rows.indices) {
                    val x = wr.getJSONObject(j)
                    val g = got[i].rows[j]
                    assertEquals("$target $i $j", x.getInt("pcell_band"), g.pcellBand)
                    assertEquals("$target $i $j", x.getInt("donor_row"), g.donorRow)
                    assertEquals("$target $i $j", x.getInt("final_row"), g.finalRow)
                    assertEquals("$target $i $j", x.getString("route_status"), g.routeStatus)
                }
            }
        }
        val dropped = e.getJSONArray("dropped_records")
        assertEquals(dropped.length(), nrca.dropped.size)
        for (i in 0 until dropped.length()) {
            val w = dropped.getJSONObject(i)
            assertEquals(w.getString("expression"), nrca.dropped[i].expression)
            assertEquals(w.getString("reason"), nrca.dropped[i].reason)
        }
    }

    @Test
    fun nrcaIsOnInTheView() {
        assertTrue(RfCardGenerator.DEFAULT_NRCA)
    }

    @Test
    fun donor0850MatchesPython() = assertMatchesPython(build(listOf("0850")), "expected/0542_0_res_nrca_0850.dat", "expected/summary_nrca_0850.json")

    @Test
    fun allDonorsTogetherMatchPython() =
        assertMatchesPython(build(mergeOrder), "expected/0542_0_res_nrca_merged.dat", "expected/summary_nrca_merged.json")

    @Test
    fun offLeavesTheEndcBuildAsItWas() {
        // Without NR-CA the build is the EN-DC one the EN-DC tests hold (RfCardEndcTest.allDonorsTogetherMatchPython).
        assertArrayEquals(fixture("expected/0542_0_res_merged.dat"), build(mergeOrder, nrca = false).efsRes!!)
    }

    @Test
    fun twoN78CarriersComeWithTheOtherBands() {
        // Stock 0542 has n78C and n78A + n78A alone and n78C with n1, n5, n8, n28; the merged build adds them next to n3
        // and the second n78 carrier next to the other bands.
        val nrca = RfCardInspect.contents(build(mergeOrder).efsRes!!).nrca.map { it.name }.toSet()
        for (name in listOf("n78C-n3A", "n78A-n78A-n1A", "n78A-n78A-n3A", "n78A-n78A-n28A", "n78C-n1A", "n78A-n78A")) {
            assertTrue("$name in ${nrca.sorted()}", name in nrca)
        }
    }

    @Test
    fun everyRowKeepsTheReceiverRulesAndEveryRecordFindsItsRow() {
        val baseRaw = readCard(base()).raw
        for (donors in listOf(listOf("0850"), mergeOrder)) {
            val raw = build(donors).raw!!
            assertEquals(emptyList<String>(), receiverClashes(baseRaw, raw, cardCmn(readCard(base()))))
            assertNull(nrcaProblem(baseRaw, raw))
        }
    }

    @Test
    fun everyStockRecordIsServedAtItsSearchKey() {
        // The model the step builds on (res_nrca.py): on every card of the OnePlus 13, every NR-CA record with a DL in
        // every band group finds, for each band group with UL as PCell, a row that serves it where the search looks.
        val folder = fixtures().resolve("mbn-all")
        val names = Files.list(folder).use { stream -> stream.map { it.fileName.toString() }.toList() }.sorted()
        var records = 0
        for (name in names) {
            val raw = runCatching { readCard(Files.readAllBytes(folder.resolve(name))).raw }.getOrNull() ?: continue
            if (!RfCardNrca.hasNrca(raw)) continue
            val card = RfCardEndc.Card(raw)
            val rrc = RfCardEndc.Rrc(field(protobufFields(raw), 7).valueBytes, RfCardEndc.NRCA_RRC)
            for (k in rrc.refs.indices) {
                val bgs = rrc.record(k).first
                if (bgs.any { RfCardEndc.bgGet(it, "dl_bw_class") == 0 }) continue
                val table = card.rows[mapOf(1 to 68, 2 to 70, 3 to 72, 4 to 74, 5 to 76).getValue(bgs.size)] ?: emptyList()
                for (pcell in bgs.indices) {
                    if (RfCardEndc.bgGet(bgs[pcell], "ul_bw_class") == 0) continue
                    assertTrue("$name ${RfCardEndc.recordExpression(bgs)}", RfCardNrca.foundRow(table, card.descriptors, card.mappings, bgs, pcell) != null)
                }
                records++
            }
        }
        assertTrue(records > 40_000)
    }

    @Test
    fun aSameBandPairOnOnePllButOtherReceiversIsRefused() {
        // n78 4RX on devices 8–11 / PLL 2 next to a 2RX on devices 8/9 / PLL 2: neither the same receivers nor apart.
        val full = listOf(0x87, 0x55) + List(16) { 255 }
        val half = listOf(0xF7, 0xF5) + List(16) { 255 }
        val other = listOf(0x65, 0x44) + List(16) { 255 }
        assertEquals("same", RfCardEndc.receiverRelation(full, full))
        assertEquals("apart", RfCardEndc.receiverRelation(full, other))
        assertNull(RfCardEndc.receiverRelation(full, half))
        assertFalse(RfCardEndc.receiverRelation(half, other) == null)
    }
}
