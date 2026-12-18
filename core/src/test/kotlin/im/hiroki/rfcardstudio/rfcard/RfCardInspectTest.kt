package im.hiroki.rfcardstudio.rfcard

import im.hiroki.rfcardstudio.rfcard.RfCardInspect.InPlace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** What the app says is in place, and that it has words for every reason. Fixtures as in [RfCardMbnTest]. */
class RfCardInspectTest {

    private fun fixtures(): Path {
        val configured = (System.getProperty("RFCARD_FIXTURES") ?: System.getenv("RFCARD_FIXTURES")).orEmpty().trim()
        assumeTrue("RFCARD_FIXTURES is not set; the rfcard fixture tests skip", configured.isNotEmpty())
        return Paths.get(configured)
    }

    private fun fixture(path: String): ByteArray = Files.readAllBytes(fixtures().resolve(path))

    @Test
    fun whatIsInPlaceIsToldApart() {
        val res = fixture("expected/stock/0542_0_res.dat")
        val cmn = fixture("expected/stock/0542_0_cmn.dat")
        val merged = fixture("expected/0542_0_res_merged.dat")
        assertEquals(RfCardInspect.Counts(132, 64, 65), RfCardInspect.contents(res).counts)
        assertEquals(InPlace.None, RfCardInspect.inPlace(null, null, res, cmn))
        assertEquals(InPlace.Half, RfCardInspect.inPlace(res, null, res, cmn))
        assertEquals(InPlace.Half, RfCardInspect.inPlace(null, cmn, res, cmn))
        assertEquals(InPlace.Stock, RfCardInspect.inPlace(res, cmn, res, cmn))
        val modified = RfCardInspect.inPlace(merged, cmn, res, cmn) as InPlace.Modified
        assertEquals(RfCardInspect.Counts(179, 181, 65), modified.contents.counts)
        assertEquals(2, modified.contents.lte.single { it.name == "8A-7A-7A-3A-3A" }.variants)
        // With UL on B7 only: on B3 it would transmit on the device n78 does (0542 has no such row of its own).
        assertEquals(1, modified.contents.endc.single { it.name == "7A-3A+n78A" }.variants)
        assertEquals(InPlace.Unreadable, RfCardInspect.inPlace(merged, res, res, cmn))
        assertEquals(InPlace.Unreadable, RfCardInspect.inPlace(merged.copyOf(merged.size / 2), cmn, res, cmn))
        assertEquals(InPlace.Unreadable, RfCardInspect.inPlace(ByteArray(3), cmn, res, cmn))
    }

    @Test
    fun aComboNameIsReadAsCarriers() {
        val parts = RfCardInspect.carriers("41C-3A+n78A-n28A")
        assertEquals(listOf("B41", "B3", "n78", "n28"), parts.map { it.bandName })
        assertEquals(listOf("41C", "3A", "n78A", "n28A"), parts.map { it.label })
        assertEquals(listOf(2, 1, 1, 1), parts.map { it.carriers })
    }

    @Test
    fun everyReasonTheCardsGiveHasWords() {
        val folder = fixtures().resolve("mbn-all")
        val cards = Files.list(folder).use { stream -> stream.map { it.fileName.toString() }.toList() }
            .mapNotNull { name -> RfCardPhone.cardOf(name)?.let { it to Files.readAllBytes(folder.resolve(name)) } }.toMap()
        val choice = RfCardDonor.choose(
            "0542", cards.getValue("0542"), cards, RfCardGenerator.DEFAULT_TARGETS + listOf("48A", "40D", "13A-2A", "66A-2A", "28A"),
            fixture("rffe_scan.dat"), ulCa = true, lowerMimo = true, endc = true,
        )
        val reasons = (choice.ranked + choice.merged!!).flatMap { c ->
            c.result.rejectedRecords.map { it.reason } + c.result.summary?.endc?.dropped.orEmpty().map { it.reason }
        }.distinct()
        assertTrue("only ${reasons.size} reasons", reasons.size > 20)
        assertEquals(emptyList<String>(), reasons.filter { LeftOut.of(it) == LeftOut.OTHER })
    }
}
