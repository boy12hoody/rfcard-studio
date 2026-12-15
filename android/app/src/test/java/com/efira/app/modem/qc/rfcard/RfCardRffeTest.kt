package com.efira.app.modem.qc.rfcard

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * RFFE matching against the OnePlus 13: its rffe_scan.dat and all 43 of its RF card MBNs (fixtures mbn-all/), checked
 * card by card against expected/rffe-all.tsv, the output of qcom-rfcard-efs-override's
 * `rffe_parse.py --scan rffe_scan.dat mbn-all`. Fixtures as in [RfCardMbnTest]; skipped when not set.
 */
class RfCardRffeTest {

    private fun fixtures(): Path {
        val configured = (System.getProperty("EFIRA_RFCARD_FIXTURES") ?: System.getenv("EFIRA_RFCARD_FIXTURES"))
            .orEmpty().trim()
        assumeTrue("EFIRA_RFCARD_FIXTURES is not set; the rfcard fixture tests skip", configured.isNotEmpty())
        return Paths.get(configured)
    }

    @Test
    fun thePhonesScanParses() {
        val bytes = Files.readAllBytes(fixtures().resolve("rffe_scan.dat"))
        assertEquals("dc1338d7dd4214fe48e635a3cea599f0f9d8a277a50c7efa467c871bff625efe", sha256Hex(bytes))
        val scan = RfCardRffe.parseScan(bytes)
        assertEquals(542L, scan.card)
        assertEquals(21, scan.devices.size)
        assertEquals(15, scan.ids.size)
    }

    @Test
    fun every43CardsMatchesThePythonTable() {
        val root = fixtures()
        val scan = RfCardRffe.parseScan(Files.readAllBytes(root.resolve("rffe_scan.dat")))
        val lines = Files.readAllLines(root.resolve("expected/rffe-all.tsv")).filter { it.isNotBlank() }
        val header = lines.first().split('\t')
        val rows = lines.drop(1).map { line -> header.zip(line.split('\t')).toMap() }
        assertEquals(43, rows.size)
        val folder = root.resolve("mbn-all")
        val files = Files.list(folder).use { stream -> stream.map { it.fileName.toString() }.toList() }
            .mapNotNull { name -> RfCardPhone.cardOf(name)?.let { it to folder.resolve(name) } }.toMap()
        assertEquals(rows.map { it.getValue("card") }.toSet(), files.keys)
        for (row in rows) {
            val card = row.getValue("card")
            val got = RfCardRffe.match(card, Files.readAllBytes(files.getValue(card)), scan)
            assertEquals("$card expected_devices", row.getValue("expected_devices").toInt(), got.expectedDevices)
            assertEquals("$card matched_ids", row.getValue("matched_ids").toInt(), got.matchedIds)
            assertEquals("$card missing_ids", row.getValue("missing_ids").toInt(), got.missingIds)
            assertEquals("$card extra_ids", row.getValue("extra_ids").toInt(), got.extraIds)
            assertEquals("$card exact_device_matches", row.getValue("exact_device_matches").toInt(), got.exactDeviceMatches)
            assertEquals("$card exact_list", row.getValue("exact_list") == "1", got.exactList)
        }
    }

    @Test
    fun aShortOrOddScanIsRejected() {
        for (bad in listOf(ByteArray(10), ByteArray(28))) {
            try {
                RfCardRffe.parseScan(bad)
                throw AssertionError("expected a rejection")
            } catch (_: IllegalArgumentException) {
            }
        }
    }
}
