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
 * The combo generator against the OnePlus 13's firmware: base card 0542 with donor 0550 (or 0552) must give
 * res_twca_routes.py's output with the metadata byte dropped. Route rows go in band order; the second index of each
 * new mapping is a 0542 field 5.31 resource picked by translating the donor row, never the donor's own index (the
 * earlier builds copied it: a175d7cb… and bc9fcb65… read 5.31 out of range). The expected numbers come from the
 * Python tool's summary.json in the fixture folder or its run (2026-12-15), never from this port. Fixtures as in
 * [RfCardMbnTest]: RFCARD_FIXTURES, skipped when it is not set.
 */
class RfCardGeneratorTest {

    private fun fixtures(): Path {
        val configured = (System.getProperty("RFCARD_FIXTURES") ?: System.getenv("RFCARD_FIXTURES"))
            .orEmpty().trim()
        assumeTrue("RFCARD_FIXTURES is not set; the rfcard fixture tests skip", configured.isNotEmpty())
        return Paths.get(configured)
    }

    private fun fixture(path: String): ByteArray = Files.readAllBytes(fixtures().resolve(path))

    private fun card(id: String): ByteArray = fixture("mbn/rf_config_${id}_0_0.mbn")

    private val all = RfCardGenerator.ORIGINAL_TARGETS + RfCardGenerator.B28_TARGETS

    private fun build(targets: List<String> = all, ulCa: Boolean = true, donor: String = "0550") =
        RfCardGenerator.generate(card("0542"), card(donor), targets, ulCa)

    @Test
    fun theDefaultsAreTheTwelveWithUlCa() {
        assertEquals(all, RfCardGenerator.DEFAULT_TARGETS)
        assertTrue(RfCardGenerator.DEFAULT_UL_CA)
        assertTrue(RfCardGenerator.DEFAULT_LOWER_MIMO)
    }

    @Test
    fun card0542WithDonor0550GivesThePythonResByteForByte() {
        val result = build()
        assertTrue("rejected: ${result.rejections}", result.accepted)
        val efs = result.efsRes!!
        assertArrayEquals("EFS res differs from res_twca_routes.py", fixture("expected/0542_0_res_b28ulca.dat"), efs)
        assertEquals(26841, efs.size)
        assertEquals("f0011eb350d212a2da6243eb5000f794af5932a5e14b449f3504c094d2cccd12", sha256Hex(efs))
    }

    @Test
    fun theDecompressedResMatchesToo() {
        // Checked on its own as well: if the zlib bytes ever differ, this says whether the content still agrees.
        val raw = build().raw!!
        assertEquals(212894, raw.size)
        assertEquals("3ea4496834c0839291eff06c5fbde8419bc4cce19c902d18ec15cdf28afb620a", sha256Hex(raw))
    }

    private fun assertSummary(expectedFile: String, result: RfCardGenerator.Result) {
        val expected = JSONObject(String(fixture(expectedFile), Charsets.UTF_8))
        val summary = result.summary!!
        assertEquals(expected.getInt("lte_before"), summary.lteBefore)
        assertEquals(expected.getInt("lte_added"), summary.lteAdded)
        assertEquals(expected.getInt("lte_after"), summary.lteAfter)
        assertEquals(expected.getInt("field6_descriptors_before"), summary.descriptorsBefore)
        assertEquals(expected.getInt("field6_descriptors_after"), summary.descriptorsAfter)
        assertEquals(expected.getInt("route_mappings_before"), summary.mappingsBefore)
        assertEquals(expected.getInt("route_mappings_after"), summary.mappingsAfter)
        assertEquals(expected.getInt("lte_resources_before"), summary.resourcesBefore)
        assertEquals(expected.getInt("lte_resources_after"), summary.resourcesAfter)
        assertEquals(expected.getInt("route_rows_reused_from_base"), summary.routeRowsReusedFromBase)
        assertEquals(expected.getInt("route_rows_reused_from_added"), summary.routeRowsReusedFromAdded)
        assertEquals(expected.getInt("target_records"), summary.targetRecords)
        assertEquals(expected.optInt("lowered_records", 0), summary.loweredRecords)
        assertEquals(expected.getInt("ul_ca_records"), summary.ulCaRecords)
        assertEquals(expected.getInt("ul_ca_route_rows"), summary.ulCaRouteRows)
        assertEquals(expected.getInt("raw_size"), summary.rawSize)
        assertEquals(expected.getString("metadata_byte"), "0x%02X".format(summary.metadataByte))
        assertEquals(expected.getInt("dat_size"), result.mbnRes!!.size)
        assertEquals(expected.getString("dat_sha256"), sha256Hex(result.mbnRes!!))
        assertEquals(expected.getString("efs_sha256"), sha256Hex(result.efsRes!!))

        val rows = expected.getJSONObject("route_rows_appended")
        assertEquals(rows.keyList().toSet(), summary.routeRowsAppended.keys.map(Int::toString).toSet())
        for (key in rows.keyList()) assertEquals("field $key", rows.getInt(key), summary.routeRowsAppended.getValue(key.toInt()))

        val unbuilt = expected.getJSONArray("targets_not_built")
        assertEquals((0 until unbuilt.length()).map { unbuilt.getString(it) }, result.unbuiltTargets)
        val dropped = expected.getJSONArray("dropped_records")
        assertEquals(dropped.length(), result.rejectedRecords.size)
        for (i in 0 until dropped.length()) {
            val w = dropped.getJSONObject(i)
            val g = result.rejectedRecords[i]
            assertEquals("dropped #$i", w.getString("target"), g.target)
            assertEquals("dropped #$i", w.getInt("donor_record_index"), g.recordIndex)
            assertEquals("dropped #$i", w.getString("reason"), g.reason)
        }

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
                val lowered = w.optJSONArray("lowered_bands")
                assertEquals(where, if (lowered == null) emptyList() else (0 until lowered.length()).map { lowered.getInt(it) }, g.loweredBands)
                val ids = w.getJSONArray("final_route_ids")
                assertEquals(where, (0 until ids.length()).map { ids.getString(it) }, g.finalRouteIds.map { "0x%04X".format(it) })
            }
        }
    }

    @Test
    fun theSummaryMatchesThePythonSummary() {
        assertSummary("expected/summary_b28ulca.json", build())
    }

    @Test
    fun theOriginalSixGiveThePythonBuild() {
        // Only 8A-3C-1A is left: the others need B7 with four antennas or band pairs 0542 never routes together.
        val result = build(RfCardGenerator.ORIGINAL_TARGETS, ulCa = false)
        assertArrayEquals(fixture("expected/0542_0_res_six.dat"), result.efsRes!!)
        assertSummary("expected/summary_six.json", result)
        assertEquals(135, result.summary!!.lteAfter)
        // None of the six has a UL CA sub-variant without a unique row, so the option changes nothing.
        assertEquals("f32935ae1bc77edc668fc4b570b07fa8611d5c3245c6f4a9fe07b75cd9c12078", sha256Hex(build(RfCardGenerator.ORIGINAL_TARGETS, ulCa = true).efsRes!!))
    }

    @Test
    fun donor0552GivesTheSameFile() {
        // The translation lands on the same 0542 resources from either international card.
        val result = build(donor = "0552")
        assertEquals("f0011eb350d212a2da6243eb5000f794af5932a5e14b449f3504c094d2cccd12", sha256Hex(result.efsRes!!))
        assertEquals(146, result.summary!!.lteAfter)
    }

    @Test
    fun everyNewMappingPointsIntoTheBaseResources() {
        // The bug this replaces: the donor's second index copied over, 68 of 101 new mappings past 0542's 148 entries.
        val result = build()
        val raw = result.raw!!
        val tables = routeNodeTables(raw)
        val resources = lteResources(raw)
        assertEquals(149, resources.size)
        for ((a, b) in tables.mappings) {
            assertTrue(a < tables.descriptors.size)
            assertTrue("sr_rsrc_idx $b", b < resources.size)
        }
        // The one appended resource: B28 DL-only on 0542's paths 73/74, first/tail values as the donor's.
        assertEquals(listOf(245, 244, 73, 0, 74, 0, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 135, 31), resources.last())
        assertEquals(1, result.summary!!.resourcesAppended)
    }

    @Test
    fun b7WithFourAntennasIsLeftOut() {
        // 0542 has B7 sig_paths for two antennas only (55/58, 56/59); the donor's third and fourth have no counterpart.
        val result = build()
        val b7 = result.rejectedRecords.filter { it.reason.startsWith("B7 sig_path ") && it.reason.endsWith(" has no base counterpart") }
        assertEquals(24, b7.size)
        assertTrue("28A-7A" in result.unbuiltTargets)
        assertTrue(b7.all { it.status == null })
    }

    @Test
    fun aTargetTheDonorLacksIsListedAndTheRestBuilt() {
        // Card 0550 has no 20A-8A record (checked with res_cht5cc.py read_card, 2026-12-15).
        val result = build(RfCardGenerator.ORIGINAL_TARGETS + "20A-8A", ulCa = false)
        assertTrue(result.accepted)
        assertEquals(listOf("20A-8A"), result.missingTargets)
        assertEquals("f32935ae1bc77edc668fc4b570b07fa8611d5c3245c6f4a9fe07b75cd9c12078", sha256Hex(result.efsRes!!))
    }

    @Test
    fun a66A2ATargetIsLeftOutBecauseNoneOfItsRoutesIsUnique() {
        // Card 0550 does carry 66A-2A, but res_twca_routes.py match_targets finds no unique route for it:
        // record 387 no_match, 388 multiple [414, 416], 389 multiple [66, 67] (run 2026-12-15).
        val result = build(RfCardGenerator.ORIGINAL_TARGETS + "66A-2A", ulCa = false)
        assertTrue(result.accepted)
        assertEquals(emptyList<String>(), result.missingTargets)
        assertTrue("66A-2A" in result.unbuiltTargets)
        val rejected = result.rejectedRecords.filter { it.target == "66A-2A" }.associateBy { it.recordIndex }
        assertEquals(setOf(387, 388, 389), rejected.keys)
        assertEquals(MatchStatus.NO_MATCH, rejected.getValue(387).status)
        assertEquals(listOf(414, 416), rejected.getValue(388).hits)
        assertEquals("multiple [66, 67]", rejected.getValue(389).reason)
    }

    @Test
    fun anAmbiguousUnmatchedOrUnroutableRouteIsLeftOut() {
        // res_twca_routes.py on card 0550 (run 2026-12-15): 48A record 434 multiple [39, 40]; 40D record 613
        // unsupported_mimo until class D was read (2026-12-16), now matched: 0542 has it already; 13A-2A record
        // 1032 no_match, 1033 and 1034 unique but B13/B2 paths 0542 does not have.
        val result = build(RfCardGenerator.ORIGINAL_TARGETS + listOf("48A", "40D", "13A-2A"), ulCa = false)
        assertTrue(result.accepted)
        val rejected = result.rejectedRecords.associateBy { it.recordIndex }
        assertEquals(MatchStatus.MULTIPLE, rejected.getValue(434).status)
        assertEquals(listOf(39, 40), rejected.getValue(434).hits)
        assertEquals(null, rejected.getValue(613).status)
        assertEquals("the base card already has it", rejected.getValue(613).reason)
        assertEquals(MatchStatus.NO_MATCH, rejected.getValue(1032).status)
        assertEquals("B13 sig_path 278 has no base counterpart", rejected.getValue(1033).reason)
        assertEquals("B2 sig_path 46 has no base counterpart", rejected.getValue(1034).reason)
        assertEquals(listOf("8A-7A-7A-3A-3A", "7A-7A-3A-3A-1A", "41C-28A-3A", "41C-3A-1A", "7A-3C-1A", "48A", "40D", "13A-2A"), result.unbuiltTargets)
    }

    @Test
    fun aSubVariantTheBaseAlreadyHasIsNotAddedAgain() {
        // 0850's 28A record is 0542's own, byte for byte; asking for it next to a combo that builds must not stop the build.
        val result = RfCardGenerator.generate(card("0542"), fixture("mbn-all/rf_config_0850_0_0.mbn"), listOf("28A", "28A-3A"), ulCa = true)
        assertTrue(result.accepted)
        assertEquals(listOf("28A"), result.unbuiltTargets)
        assertTrue(result.rejectedRecords.any { it.target == "28A" && it.reason == "the base card already has it" })
    }

    @Test
    fun aDonorWithoutTheTargetsIsRejected() {
        // res_twca_routes.py with donor 0540: "nothing to build: missing=[all six]".
        val result = build(RfCardGenerator.ORIGINAL_TARGETS, ulCa = false, donor = "0540")
        assertFalse(result.accepted)
        assertNull(result.efsRes)
        assertEquals(RfCardGenerator.ORIGINAL_TARGETS, result.missingTargets)
    }

    @Test
    fun withoutUlCaTheUlCaSubVariantsAreLeftOut() {
        // res_twca_routes.py without --ul-ca (run 2026-12-16): 142 LTE combos, EFS b367a693…; the 14 UL CA records
        // are left out as no_match.
        val result = build(ulCa = false)
        assertEquals("b367a69385505292e3d3e24dd8ab6ae1cd4cc6347085cf161127e723e69cda75", sha256Hex(result.efsRes!!))
        assertEquals(142, result.summary!!.lteAfter)
        val noMatch = result.rejectedRecords.filter { it.status == MatchStatus.NO_MATCH }.map { it.recordIndex }.toSet()
        assertTrue(noMatch.containsAll(setOf(805, 806, 808, 809, 817, 818, 820, 821, 829, 851, 852, 854, 861, 870)))
    }

    @Test
    fun everyRouteTableStaysInBandOrderAndEveryAddedRowIsFound() {
        // The modem finds a row with a lower-bound search over the table in band order (QSH trace 2026-12-15:
        // probes 38, 19, 9, 14, 17, 18 for B3+B7 over 76 rows). Rows appended out of order were never found, and
        // FET's 28A-7A-3A then crash-looped the modem (trm_rf_alloc.cpp:1696, bands 0x8000044).
        val result = build()
        val tables = routeNodeTables(result.raw!!)
        val rows = routeFields(result.raw!!)
        for ((number, table) in rows) {
            assertEquals("field $number", emptyList<Int>(), bandOrderInversions(table, tables.descriptors, tables.mappings))
        }
        for ((target, variants) in result.summary!!.targets) {
            for (v in variants) {
                assertTrue("$target row ${v.finalRow}", reachable(rows.getValue(v.donorField), v.finalRow, tables.descriptors, tables.mappings))
            }
        }
        val keys = rows.getValue(38).map { rowBandKey(it, tables.descriptors, tables.mappings) }
        assertEquals(listOf(3, 7), keys[lowerBound(keys, listOf(3, 7))])
    }

    @Test
    fun theBaseCmnGivesEachPathItsLnaInputs() {
        // QSH trace 2026-12-15: B3 36 and B7 56 are both device 0, B8 63 also device 0; the cmn says 36 and 56 use
        // transceiver 70 port 8 and 63 port 1. No stock 0542 row puts two bands on one LNA input.
        val lna = lnaPorts(cardCmn(readCard(card("0542"))))
        assertEquals(201, lna.size)
        assertEquals(setOf(70 to 8), lna.getValue(36))
        assertEquals(setOf(70 to 8), lna.getValue(56))
        assertEquals(setOf(70 to 1), lna.getValue(63))
        assertEquals(setOf(69 to 0), lna.getValue(73))
    }

    @Test
    fun noNewRowPutsTwoBandsOnOneLnaInput() {
        val result = build()
        val raw = result.raw!!
        val tables = routeNodeTables(raw)
        val resources = lteResources(raw)
        val lna = lnaPorts(cardCmn(readCard(card("0542"))))
        for ((target, variants) in result.summary!!.targets) {
            for (v in variants) {
                val row = routeFields(raw).getValue(v.donorField)[v.finalRow]
                val parts = row.dropLast(1).map { id ->
                    val (a, b) = tables.mappings[id]
                    descriptorBand(tables.descriptors[a]) to resourcePaths(resources[b]).flatMap { lna.getValue(it) }.toSet()
                }
                for (i in parts.indices) for (j in i + 1 until parts.size) {
                    if (parts[i].first == parts[j].first) continue
                    assertTrue("$target row ${v.finalRow}", parts[i].second.intersect(parts[j].second).isEmpty())
                }
            }
        }
    }

    @Test
    fun aB7PairingTheBaseNeverRoutesIsLeftOutEvenWithSeparateLnaInputs() {
        // 2026-12-15 21:44 on the phone: a build that accepted mid/high-band pairings on separate LNA inputs alone took
        // 28A-7A-3A from donor 0850 (B28 PCell, B3 on 35/38/41/43, B7 on 56/59). FET configured it and the modem
        // crash-looped: trm_rf_alloc.cpp:1696 RF alloc returned FALSE for bands 0x8000044. With donor 0850 the build
        // must be the one that ran clean on the phone before (EFS f218c1d7…, 162 LTE combos), without that combo, and since
        // 2026-12-16 without the one record whose row gave two bands one receiver (161), and since 2026-12-18 without
        // the five UL CA sub-variants whose two bands transmitted through one tracker output (156).
        val result = RfCardGenerator.generate(card("0542"), fixture("mbn-all/rf_config_0850_0_0.mbn"), all, ulCa = true)
        assertEquals("b1985553e33ab640e9771da3932ed78d428486889e93054bd325be18db68b490", sha256Hex(result.efsRes!!))
        assertEquals(156, result.summary!!.lteAfter)
        assertEquals(listOf("8A-7A-7A-3A-3A", "7A-7A-3A-3A-1A", "7A-3C-1A", "28A-7A-3A", "28A-7A-1A", "28A-7A"), result.unbuiltTargets)
        // No built row pairs B7 with anything but what stock 0542 pairs it with: B7 is in none of them.
        assertTrue(result.summary!!.targets.keys.none { "7A" in it })
        assertTrue(build().summary!!.targets.keys.none { "7A" in it })
    }

    // ---- Lowered MIMO (res_twca_routes.py --lower-mimo) ----

    @Test
    fun loweredMimoMatchesPythonByteForByte() {
        val result = RfCardGenerator.generate(card("0542"), card("0550"), all, ulCa = true, lowerMimo = true)
        assertArrayEquals(fixture("expected/0542_0_res_lowered.dat"), result.efsRes!!)
        assertEquals("5cb93e0a17dd4c951713b03efdd42116d1d2aefdfaa0f43c943946b3ad50b83f", sha256Hex(result.efsRes!!))
        assertSummary("expected/summary_lowered.json", result)
        assertEquals(160, result.summary!!.lteAfter)
        assertEquals(14, result.summary!!.loweredRecords)
        assertEquals(listOf("7A-7A-3A-3A-1A", "7A-3C-1A"), result.unbuiltTargets)
    }

    @Test
    fun loweredMimoWithDonor0850MatchesPython() {
        val result = RfCardGenerator.generate(card("0542"), fixture("mbn-all/rf_config_0850_0_0.mbn"), all, ulCa = true, lowerMimo = true)
        assertArrayEquals(fixture("expected/0542_0_res_lowered_0850.dat"), result.efsRes!!)
        assertEquals("221160401bd1c08d88f1fc354ef1e136a2c5dc4bb9086d944a3ca296f081eae5", sha256Hex(result.efsRes!!))
        assertSummary("expected/summary_lowered_0850.json", result)
        assertEquals(165, result.summary!!.lteAfter)
        assertEquals(9, result.summary!!.loweredRecords)
    }

    @Test
    fun aLoweredB7RowUsesOnlyThePairingsStock0542Has() {
        // Stock 0542 routes B7 four ways: B7 56/59 (+TX 61) with B3 41/43 or B1 21/23, and B7 55/58 with B3 42/44
        // (+TX 46) or B1 22/24 (+TX 28). The switch on the first antenna (cmn device 61 port 10) is at 0b for B7 and
        // 00 or 03 for B1/B3, so they cannot share it. Every built row with B7 must be one of these, plus low bands,
        // and no resource may carry a value other than 0 after a sig_path (0542 never does; the donors use 1 and 2).
        for (donor in listOf(card("0550"), fixture("mbn-all/rf_config_0850_0_0.mbn"))) {
            val result = RfCardGenerator.generate(card("0542"), donor, all, ulCa = true, lowerMimo = true)
            val raw = result.raw!!
            val tables = routeNodeTables(raw)
            val resources = lteResources(raw)
            val rows = routeFields(raw)
            val allowed = setOf(
                setOf(56, 59) to setOf(41, 43), setOf(56, 59) to setOf(21, 23),
                setOf(55, 58) to setOf(42, 44), setOf(55, 58) to setOf(22, 24),
            )
            var b7Rows = 0
            for ((target, variants) in result.summary!!.targets) {
                for (v in variants) {
                    val parts = rows.getValue(v.donorField)[v.finalRow].dropLast(1).map { id ->
                        val (a, b) = tables.mappings[id]
                        descriptorBand(tables.descriptors[a]) to resources[b]
                    }
                    val b7 = parts.filter { it.first == 7 }.map { (2 until 10 step 2).map { k -> it.second[k] }.filter { p -> p != 255 }.toSet() }.toSet()
                    if (b7.isEmpty()) continue
                    b7Rows++
                    assertEquals("$target: one B7 path set per row", 1, b7.size)
                    for ((band, values) in parts) {
                        if (band == 7 || band in LOW_BANDS) continue
                        val rx = (2 until 10 step 2).map { values[it] }.filter { it != 255 }.toSet()
                        assertTrue("$target: B7 ${b7.first()} with B$band $rx", (b7.first() to rx) in allowed)
                    }
                }
            }
            assertTrue(b7Rows > 0)
            assertTrue(resources.all { values -> (3 until 14 step 2).all { values[it] == 0 || values[it] == 255 } })
        }
    }

    @Test
    fun aUlCaSubVariantIsNeverLowered() {
        val result = RfCardGenerator.generate(card("0542"), card("0550"), all, ulCa = true, lowerMimo = true)
        val lowered = result.summary!!.targets.values.flatten().filter { it.loweredBands.isNotEmpty() }
        assertTrue(lowered.isNotEmpty())
        // One UL band in every lowered record: ";A[" once in its expression.
        assertTrue(lowered.all { it.rrcExpression.split(";A[").size == 2 })
    }

    @Test
    fun withoutLoweredMimoNothingChanges() {
        assertEquals("f0011eb350d212a2da6243eb5000f794af5932a5e14b449f3504c094d2cccd12", sha256Hex(RfCardGenerator.generate(card("0542"), card("0550"), all, ulCa = true, lowerMimo = false).efsRes!!))
        assertEquals(0, build().summary!!.loweredRecords)
    }

    @Test
    fun resourcesRoundTrip() {
        val values = listOf(135, 85, 55, 0, 58, 0, 56, 0, 59, 0, 255, 255, 255, 255, 255, 255, 138, 30)
        assertEquals(values, resourceValues(encodeResource(values)))
        assertEquals(listOf(55, 58, 56, 59), resourcePaths(values))
        assertEquals(4 to 0, resourceShape(values))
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
