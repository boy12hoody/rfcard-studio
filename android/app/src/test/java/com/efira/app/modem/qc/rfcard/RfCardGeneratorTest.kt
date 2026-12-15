package com.efira.app.modem.qc.rfcard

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
 * The combo generator against the OnePlus 13's firmware: base card 0542, donor 0550 and the six default targets
 * must give the RES the phone runs now (res_twca_routes.py's output with the metadata byte dropped; 153 LTE
 * combos on 0xB0CD). The expected numbers come from the Python tool's summary.json in the fixture folder, never
 * from this port. Fixtures as in [RfCardMbnTest]: EFIRA_RFCARD_FIXTURES, skipped when it is not set.
 */
class RfCardGeneratorTest {

    private fun fixtures(): Path {
        val configured = (System.getProperty("EFIRA_RFCARD_FIXTURES") ?: System.getenv("EFIRA_RFCARD_FIXTURES"))
            .orEmpty().trim()
        assumeTrue("EFIRA_RFCARD_FIXTURES is not set; the rfcard fixture tests skip", configured.isNotEmpty())
        return Paths.get(configured)
    }

    private fun fixture(path: String): ByteArray = Files.readAllBytes(fixtures().resolve(path))

    private fun card(id: String): ByteArray = fixture("mbn/rf_config_${id}_0_0.mbn")

    private fun build(targets: List<String> = RfCardGenerator.ORIGINAL_TARGETS) =
        RfCardGenerator.generate(card("0542"), card("0550"), targets)

    @Test
    fun card0542WithDonor0550GivesThePhonesResByteForByte() {
        val result = build()
        assertTrue("rejected: ${result.rejections}", result.accepted)
        val efs = result.efsRes!!
        assertArrayEquals("EFS res differs from the file on the phone", fixture("expected/0542_0_res_twca.dat"), efs)
        assertEquals(27284, efs.size)
        assertEquals("3d51723ed9594c917485ecf4a1b550514706a0261fe34c676653e0f542cf8456", sha256Hex(efs))
    }

    @Test
    fun theDecompressedResMatchesToo() {
        // Checked on its own as well: if the zlib bytes ever differ, this says whether the content still agrees.
        val result = build()
        val raw = result.raw!!
        assertEquals(213909, raw.size)
        assertEquals("4c0d4909a5343c348a86a8ec76483e33a8af94d3d3db4843ef475a0b26d407fb", sha256Hex(raw))
        assertArrayEquals(raw, RfCardZlib.decompress(result.efsRes!!, 5))
    }

    @Test
    fun theSummaryMatchesThePythonSummary() {
        val expected = JSONObject(String(fixture("expected/summary.json"), Charsets.UTF_8))
        val result = build()
        val summary = result.summary!!
        assertEquals(expected.getInt("lte_before"), summary.lteBefore)
        assertEquals(expected.getInt("lte_added"), summary.lteAdded)
        assertEquals(expected.getInt("lte_after"), summary.lteAfter)
        assertEquals(expected.getInt("field6_descriptors_before"), summary.descriptorsBefore)
        assertEquals(expected.getInt("field6_descriptors_after"), summary.descriptorsAfter)
        assertEquals(expected.getInt("field6_descriptors_appended"), summary.descriptorsAppended)
        assertEquals(expected.getInt("route_mappings_before"), summary.mappingsBefore)
        assertEquals(expected.getInt("route_mappings_after"), summary.mappingsAfter)
        assertEquals(expected.getInt("route_mappings_appended"), summary.mappingsAppended)
        assertEquals(expected.getInt("route_rows_reused_from_base"), summary.routeRowsReusedFromBase)
        assertEquals(expected.getInt("route_rows_reused_from_added"), summary.routeRowsReusedFromAdded)
        assertEquals(expected.getInt("target_records"), summary.targetRecords)
        assertEquals(expected.getInt("raw_size"), summary.rawSize)
        assertEquals(expected.getString("metadata_byte"), "0x%02X".format(summary.metadataByte))
        assertEquals(expected.getInt("dat_size"), result.mbnRes!!.size)
        assertEquals(expected.getString("dat_sha256"), sha256Hex(result.mbnRes!!))

        val rows = expected.getJSONObject("route_rows_appended")
        assertEquals(rows.keyList().toSet(), summary.routeRowsAppended.keys.map(Int::toString).toSet())
        for (key in rows.keyList()) assertEquals("field $key", rows.getInt(key), summary.routeRowsAppended.getValue(key.toInt()))

        val targets = expected.getJSONObject("targets")
        assertEquals(targets.keyList().toSet(), summary.targets.keys)
        for (target in targets.keyList()) {
            val want = targets.getJSONArray(target)
            val got = summary.targets.getValue(target)
            assertEquals("$target sub-variants", want.length(), got.size)
            for (i in 0 until want.length()) {
                val w = want.getJSONObject(i)
                val g = got[i]
                val where = "$target #$i"
                assertEquals(where, w.getInt("donor_record_index"), g.donorRecordIndex)
                assertEquals(where, w.getString("rrc_expression"), g.rrcExpression)
                assertEquals(where, w.getString("rrc_record_sha256"), g.rrcRecordSha256)
                assertEquals(where, w.getInt("donor_field"), g.donorField)
                assertEquals(where, w.getInt("donor_row"), g.donorRow)
                assertEquals(where, w.getInt("final_row"), g.finalRow)
                assertEquals(where, w.getString("route_status"), g.routeStatus)
                val ids = w.getJSONArray("final_route_ids")
                assertEquals(where, (0 until ids.length()).map { ids.getString(it) }, g.finalRouteIds.map { "0x%04X".format(it) })
            }
        }
    }

    @Test
    fun aTargetTheDonorLacksIsRejectedNotSkipped() {
        // Card 0550 has no 20A-8A record (checked with res_cht5cc.py read_card, 2026-12-15).
        val result = build(RfCardGenerator.ORIGINAL_TARGETS + "20A-8A")
        assertFalse(result.accepted)
        assertNull(result.efsRes)
        assertNull(result.summary)
        assertEquals(listOf("20A-8A"), result.missingTargets)
        assertTrue(result.rejections.joinToString(), result.rejections.any { "20A-8A" in it })
    }

    @Test
    fun a66A2ATargetIsRejectedBecauseNoneOfItsRoutesIsUnique() {
        // Card 0550 does carry 66A-2A, but res_twca_routes.py match_targets finds no unique route for it:
        // record 387 no_match, 388 multiple [414, 416], 389 multiple [66, 67] (run 2026-12-15).
        val result = build(RfCardGenerator.ORIGINAL_TARGETS + "66A-2A")
        assertFalse(result.accepted)
        assertNull(result.efsRes)
        assertEquals(emptyList<String>(), result.missingTargets)
        val rejected = result.rejectedRecords.associateBy { it.recordIndex }
        assertEquals(setOf(387, 388, 389), rejected.keys)
        assertEquals(MatchStatus.NO_MATCH, rejected.getValue(387).status)
        assertEquals(listOf(414, 416), rejected.getValue(388).hits)
        assertEquals(listOf(66, 67), rejected.getValue(389).hits)
    }

    @Test
    fun anAmbiguousOrUnmatchedRouteIsRejected() {
        // Statuses from res_twca_routes.py match_targets on card 0550 (run 2026-12-15):
        // 48A record 434 multiple [39, 40]; 40D record 613 unsupported_mimo; 13A-2A record 1032 no_match,
        // 1033 unique [295], 1034 unique [54].
        val result = build(RfCardGenerator.ORIGINAL_TARGETS + listOf("48A", "40D", "13A-2A"))
        assertFalse(result.accepted)
        assertEquals(emptyList<String>(), result.missingTargets)
        val rejected = result.rejectedRecords.associateBy { it.recordIndex }
        assertEquals(setOf(434, 613, 1032), rejected.keys)
        assertEquals(MatchStatus.MULTIPLE, rejected.getValue(434).status)
        assertEquals(listOf(39, 40), rejected.getValue(434).hits)
        assertEquals(MatchStatus.UNSUPPORTED_MIMO, rejected.getValue(613).status)
        assertEquals(MatchStatus.NO_MATCH, rejected.getValue(1032).status)
        assertEquals(3, result.rejections.size)
    }

    @Test
    fun aDonorWithoutTheTargetsIsRejected() {
        // res_twca_routes.py with donor 0540: "donor route matching failed: missing=[all six]".
        val result = RfCardGenerator.generate(card("0542"), card("0540"), RfCardGenerator.ORIGINAL_TARGETS)
        assertFalse(result.accepted)
        assertEquals(RfCardGenerator.ORIGINAL_TARGETS, result.missingTargets)
    }

    // ---- B28 targets and UL CA ----
    // Expected values from res_twca_routes.py --ul-ca (qcom-rfcard-efs-override, 2026-12-15) on the same MBNs,
    // its res.dat put through dat_to_efs.py; never from this port.

    @Test
    fun theOriginalSixAreUnchangedWithUlCa() {
        // None of the six has a UL CA sub-variant without a unique row, so the option changes nothing.
        val result = RfCardGenerator.generate(card("0542"), card("0550"), RfCardGenerator.ORIGINAL_TARGETS, ulCa = true)
        assertEquals("3d51723ed9594c917485ecf4a1b550514706a0261fe34c676653e0f542cf8456", sha256Hex(result.efsRes!!))
        assertEquals(0, result.summary!!.ulCaRecords)
    }

    @Test
    fun b28TargetsNeedUlCa() {
        // Without --ul-ca Python stops: 14 records no_match, every one with UL on two components.
        val result = RfCardGenerator.generate(card("0542"), card("0550"), RfCardGenerator.DEFAULT_TARGETS)
        assertFalse(result.accepted)
        assertEquals(14, result.rejectedRecords.size)
        assertTrue(result.rejectedRecords.all { it.status == MatchStatus.NO_MATCH && it.expression.split(";A[1]").size - 1 >= 2 })
        assertEquals(
            setOf(805, 806, 808, 809, 817, 818, 820, 821, 829, 851, 852, 854, 861, 870),
            result.rejectedRecords.map { it.recordIndex }.toSet(),
        )
    }

    @Test
    fun b28TargetsWithUlCaMatchPythonByteForByte() {
        val result = RfCardGenerator.generate(card("0542"), card("0550"), RfCardGenerator.DEFAULT_TARGETS, ulCa = true)
        assertTrue("rejected: ${result.rejections}", result.accepted)
        val summary = result.summary!!
        assertEquals(132, summary.lteBefore)
        assertEquals(184, summary.lteAfter)
        assertEquals(14, summary.ulCaRecords)
        assertEquals(28, summary.ulCaRouteRows)
        assertEquals(60, summary.descriptorsAppended)
        assertEquals(101, summary.mappingsAppended)
        assertEquals(mapOf(40 to 46, 38 to 12, 44 to 8), summary.routeRowsAppended)
        assertEquals("3af7c3aba5d1356d81ed20abc46b644acf1a5582c4d2c506c585e15144258c6e", sha256Hex(result.efsRes!!))
        // A UL CA record goes into the RRC table once even though it brings two rows.
        val b28737 = summary.targets.getValue("28A-7A")
        assertEquals(4, b28737.size)
        assertEquals(3, b28737.map { it.rrcRecordSha256 }.distinct().size)
    }

    @Test
    fun donor0552GivesItsOwnPythonOutput() {
        val result = RfCardGenerator.generate(card("0542"), card("0552"), RfCardGenerator.DEFAULT_TARGETS, ulCa = true)
        assertTrue("rejected: ${result.rejections}", result.accepted)
        assertEquals(184, result.summary!!.lteAfter)
        assertEquals(61, result.summary!!.descriptorsAppended)
        assertEquals("176971c4c5af1b71927e5b58aeb03b03634a332c64ac266b01d2dda3c41b67e0", sha256Hex(result.efsRes!!))
    }

    @Test
    fun garbageIsRejectedWithoutThrowing() {
        val result = RfCardGenerator.generate(byteArrayOf(1, 2, 3), byteArrayOf(4, 5, 6))
        assertFalse(result.accepted)
        assertEquals(1, result.rejections.size)
    }

    @Test
    fun typedTargetsAreSplitAndChecked() {
        val (keys, bad) = RfCardGenerator.parseTargets("8a-3c-1a, 41C-3A-1A\n41C-3A-1A;  7A  B3, 3c-")
        assertEquals(listOf("8A-3C-1A", "41C-3A-1A", "7A"), keys)
        assertEquals(listOf("B3", "3C-"), bad)
        assertEquals(RfCardGenerator.DEFAULT_TARGETS, RfCardGenerator.parseTargets(RfCardGenerator.DEFAULT_TARGETS.joinToString(", ")).first)
    }

    @Test
    fun insertAfterPlacesTheNewFieldAfterTheLastOccurrence() {
        // field 1 (bytes "a"), field 1 (bytes "b"), field 3 (bytes "c")
        val data = byteArrayOf(0x0A, 1, 'a'.code.toByte(), 0x0A, 1, 'b'.code.toByte(), 0x1A, 1, 'c'.code.toByte())
        val out = RfCardGenerator.insertAfter(data, 1, 2, byteArrayOf(0x7F))
        assertEquals(listOf(1, 1, 2, 3), protobufFields(out).map { it.number })
        assertArrayEquals(byteArrayOf(0x7F), protobufFields(out)[2].valueBytes)
    }
}

/** The keys of a JSON object (the Android stubs the tests compile against have keys(), not keySet()). */
private fun JSONObject.keyList(): List<String> = keys().asSequence().toList()
