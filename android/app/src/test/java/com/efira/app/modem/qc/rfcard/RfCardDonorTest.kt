package com.efira.app.modem.qc.rfcard

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Base64

/**
 * Donor choice and the phone listing. The fixture test uses the OnePlus 13's cards 0540–0552 (EFIRA_RFCARD_FIXTURES,
 * skipped when it is not set). Reference numbers from res_twca_routes.py with base 0542 (run 2026-12-15):
 * donor 0550 and 0551 append 42 descriptors and 59 mappings each, 0552 appends 43 and 59, 0540 lacks all six targets.
 */
class RfCardDonorTest {

    private fun fixtures(): Path {
        val configured = (System.getProperty("EFIRA_RFCARD_FIXTURES") ?: System.getenv("EFIRA_RFCARD_FIXTURES"))
            .orEmpty().trim()
        assumeTrue("EFIRA_RFCARD_FIXTURES is not set; the rfcard fixture tests skip", configured.isNotEmpty())
        return Paths.get(configured)
    }

    @Test
    fun card0550IsPickedForCard0542() {
        val folder = fixtures().resolve("mbn")
        val cards = Files.list(folder).use { stream -> stream.map { it.fileName.toString() }.toList() }
            .mapNotNull { name -> RfCardPhone.cardOf(name)?.let { it to Files.readAllBytes(folder.resolve(name)) } }
            .toMap()
        assertEquals(setOf("0540", "0541", "0542", "0543", "0550", "0551", "0552"), cards.keys)
        val choice = RfCardDonor.choose("0542", cards.getValue("0542"), cards, RfCardGenerator.DEFAULT_TARGETS)
        assertEquals("0550", choice.best!!.card)
        // The base itself is never a candidate; accepted ones rank first.
        assertEquals(listOf("0550", "0551", "0552", "0540", "0541", "0543"), choice.ranked.map { it.card })
        val byCard = choice.ranked.associateBy { it.card }
        assertEquals(42, byCard.getValue("0551").result.summary!!.descriptorsAppended)
        assertEquals(59, byCard.getValue("0551").result.summary!!.mappingsAppended)
        assertEquals(43, byCard.getValue("0552").result.summary!!.descriptorsAppended)
        assertEquals(RfCardGenerator.DEFAULT_TARGETS, byCard.getValue("0540").result.missingTargets)
    }

    @Test
    fun noAcceptedDonorMeansNoChoice() {
        val choice = RfCardDonor.choose("0542", byteArrayOf(1), mapOf("0542" to byteArrayOf(1), "0550" to byteArrayOf(2)), RfCardGenerator.DEFAULT_TARGETS)
        assertNull(choice.best)
        assertEquals(listOf("0550"), choice.ranked.map { it.card })
    }

    @Test
    fun cardIdsComeFromTheFileNames() {
        assertEquals("0542", RfCardPhone.cardOf("/vendor/firmware_mnt/image/modem_pr/mcfg/configs/mcfg_ddr/rf/rf_config_0542_0_0.mbn"))
        assertEquals("0542", RfCardPhone.cardOf("rf_config_0542_0_0.mbn"))
        assertNull(RfCardPhone.cardOf("/x/rf_config_0542_1_0.mbn"))
        assertNull(RfCardPhone.cardOf("/x/mcfg_sw.mbn"))
        assertEquals("0542", RfCardPhone.cardId(542))
        assertEquals("/rfc/0542_0_res.dat", RfCardPhone.resPath("0542"))
        assertEquals("/rfc/0542_0_cmn.dat", RfCardPhone.cmnPath("0542"))
    }

    @Test
    fun aListingKeepsTheFirstPathOfEachCard() {
        val listing = """
            /vendor/firmware_mnt/a/rf_config_0550_0_0.mbn
            /vendor/firmware_mnt/a/rf_config_0542_0_0.mbn
            /vendor/firmware_mnt/b/rf_config_0542_0_0.mbn
            find: /vendor/firmware_mnt/x: Permission denied
        """.trimIndent()
        val cards = RfCardPhone.parseListing(listing)
        assertEquals(listOf("0542", "0550"), cards.keys.toList())
        assertEquals("/vendor/firmware_mnt/a/rf_config_0542_0_0.mbn", cards["0542"])
    }

    @Test
    fun aDumpDecodesEachLine() {
        val bytes = byteArrayOf(0x7F, 0x45, 0x4C, 0x46, 0, -1)
        val dump = "/x/rf_config_0542_0_0.mbn ${Base64.getEncoder().encodeToString(bytes)}\n/x/rf_config_0550_0_0.mbn \n"
        val read = RfCardPhone.parseDump(dump)
        assertEquals(setOf("/x/rf_config_0542_0_0.mbn"), read.keys)
        assertArrayEquals(bytes, read["/x/rf_config_0542_0_0.mbn"])
        assertTrue(RfCardPhone.parseDump("").isEmpty())
    }
}
