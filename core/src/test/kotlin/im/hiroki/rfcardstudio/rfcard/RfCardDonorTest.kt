package im.hiroki.rfcardstudio.rfcard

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
 * Donor choice and the phone listing. The fixture test uses the OnePlus 13's cards 0540–0552 (RFCARD_FIXTURES,
 * skipped when it is not set). Reference numbers from res_twca_routes.py with base 0542 (run 2026-12-15, resources
 * translated to 0542's 5.31): with the six targets donors 0550, 0551 and 0552 each build 8A-3C-1A's 3 sub-variants,
 * appending 1 descriptor and 1 mapping; 0540 lacks all six targets.
 */
class RfCardDonorTest {

    private companion object {
        const val EVERY_COMBO_SHA256 = "880cae77d9a01c1d681f2a03d1f2ef0e8b7aa2336836a5b70c12e0b468f03e3a"
    }

    @Test
    fun buildsSideBySideFitTheHeap() {
        val mb = 1L shl 20
        assertEquals(2, RfCardDonor.buildThreads(256 * mb, 8))
        assertEquals(5, RfCardDonor.buildThreads(512 * mb, 8))
        assertEquals(8, RfCardDonor.buildThreads(4096 * mb, 16))
        assertEquals(4, RfCardDonor.buildThreads(4096 * mb, 4))
        assertEquals(1, RfCardDonor.buildThreads(64 * mb, 8))
    }

    private fun fixtures(): Path {
        val configured = (System.getProperty("RFCARD_FIXTURES") ?: System.getenv("RFCARD_FIXTURES"))
            .orEmpty().trim()
        assumeTrue("RFCARD_FIXTURES is not set; the rfcard fixture tests skip", configured.isNotEmpty())
        return Paths.get(configured)
    }

    @Test
    fun card0550IsPickedForCard0542() {
        val folder = fixtures().resolve("mbn")
        val cards = Files.list(folder).use { stream -> stream.map { it.fileName.toString() }.toList() }
            .mapNotNull { name -> RfCardPhone.cardOf(name)?.let { it to Files.readAllBytes(folder.resolve(name)) } }
            .toMap()
        assertEquals(setOf("0540", "0541", "0542", "0543", "0550", "0551", "0552"), cards.keys)
        // Without the phone's RFFE scan: the fallback order (fewest descriptors, mappings, card id).
        val choice = RfCardDonor.choose("0542", cards.getValue("0542"), cards, RfCardGenerator.ORIGINAL_TARGETS)
        assertEquals("0550", choice.best!!.card)
        // The base itself is never a candidate; accepted ones rank first.
        assertEquals(listOf("0550", "0551", "0552", "0540", "0541", "0543"), choice.ranked.map { it.card })
        val byCard = choice.ranked.associateBy { it.card }
        assertEquals(1, byCard.getValue("0551").result.summary!!.descriptorsAppended)
        assertEquals(1, byCard.getValue("0551").result.summary!!.mappingsAppended)
        assertEquals(1, byCard.getValue("0552").result.summary!!.descriptorsAppended)
        assertEquals(3, byCard.getValue("0552").result.summary!!.targetRecords)
        assertEquals(RfCardGenerator.ORIGINAL_TARGETS, byCard.getValue("0540").result.missingTargets)
    }

    @Test
    fun withThePhonesScanTheCardThatAddsMostComesFirst() {
        // RFFE match (rffe-all.tsv): 0552 has 19 of the phone's 21 devices exactly, 0550/0551 18, 068x at most 11,
        // 085x 8. Donors that build any of the six (res_twca_routes.py over the 42, 2026-12-15): 055x, 068x, 085x.
        // 085x builds 14 sub-variants (with 41C), 055x 3: what a card adds ranks before its RFFE match, which only
        // orders cards that add as much.
        val root = fixtures()
        val folder = root.resolve("mbn-all")
        val cards = Files.list(folder).use { stream -> stream.map { it.fileName.toString() }.toList() }
            .mapNotNull { name -> RfCardPhone.cardOf(name)?.let { it to Files.readAllBytes(folder.resolve(name)) } }
            .toMap()
        assertEquals(43, cards.size)
        val scan = Files.readAllBytes(root.resolve("rffe_scan.dat"))
        val choice = RfCardDonor.choose("0542", cards.getValue("0542"), cards, RfCardGenerator.ORIGINAL_TARGETS, scan)
        assertNull(choice.scanProblem)
        assertEquals(42, choice.ranked.size)
        val accepted = choice.ranked.filter { it.result.accepted }
        assertEquals(setOf("0550", "0551", "0552", "0680", "0681", "0682", "0850", "0851", "0852"), accepted.map { it.card }.toSet())
        assertEquals(14, choice.best!!.result.summary!!.targetRecords)
        assertEquals("0850", choice.best!!.card)
        // Records never increase down the list.
        val records = accepted.map { it.result.summary!!.targetRecords }
        assertEquals(records.sortedDescending(), records)
        // 0552 still leads the cards that build as many as it does: 19 devices against 18 for 0550/0551, which tie on
        // everything else, so the lower card first.
        assertEquals(listOf("0552", "0550", "0551"), accepted.filter { it.card.startsWith("055") }.map { it.card })
        assertEquals(19, accepted.first { it.card == "0552" }.rffe!!.exactDeviceMatches)
        assertEquals(21, accepted.first { it.card == "0552" }.rffe!!.scanDevices)
        val build0550 = accepted.first { it.card == "0550" }.result.efsRes!!
        assertArrayEquals(Files.readAllBytes(root.resolve("expected/0542_0_res_six.dat")), build0550)
    }

    @Test
    fun allAcceptedDonorsAreMergedStartingWithTheOneThatBuildsMost() {
        // The view's defaults. 0850 builds most (38 sub-variants against 28 for 0552), so it is the best single donor
        // and the merge starts with it. The merged build that ran on the phone (2026-12-16, d9f3f2d9…) had rows that
        // give two bands one receiver; this is it without them.
        val root = fixtures()
        val folder = root.resolve("mbn-all")
        val cards = Files.list(folder).use { stream -> stream.map { it.fileName.toString() }.toList() }
            .mapNotNull { name -> RfCardPhone.cardOf(name)?.let { it to Files.readAllBytes(folder.resolve(name)) } }
            .toMap()
        val scan = Files.readAllBytes(root.resolve("rffe_scan.dat"))
        val choice = RfCardDonor.choose(
            "0542", cards.getValue("0542"), cards, RfCardGenerator.DEFAULT_TARGETS, scan, ulCa = true, lowerMimo = true, endc = true,
        )
        assertEquals("0850", choice.best!!.card)
        val merged = choice.merged!!
        assertEquals(RfCardDonor.MERGED, merged.card)
        assertEquals(listOf("0850", "0851", "0852", "0552", "0550", "0551", "0682", "0680", "0681"), merged.result.summary!!.addedByDonor.keys.toList())
        // The merge goes in the ranked order, so the best single donor leads it.
        assertEquals(choice.ranked.filter { it.result.accepted }.map { it.card }, merged.result.summary!!.addedByDonor.keys.toList())
        assertArrayEquals(Files.readAllBytes(root.resolve("expected/0542_0_res_merged.dat")), merged.result.efsRes!!)
        // All 42 other cards as donors, alone and merged: no EN-DC step fails its own checks.
        (choice.ranked + merged).forEach { assertNoFailedEndc(it.result) }
    }

    @Test
    fun theAppTakesEveryComboTheOtherCardsHave() {
        // What the app builds (targets null): every LTE CA combo of the other 42 cards, and EN-DC of every band, that
        // 0542's paths can carry, with UL CA and lowered MIMO, class D and E, and rows that differ only in byte 11.
        // res_twca_routes.py --targets all --ul-ca --lower-mimo --endc with the same donors in the same order gives
        // the same file (2026-12-16).
        val root = fixtures()
        val folder = root.resolve("mbn-all")
        val cards = Files.list(folder).use { stream -> stream.map { it.fileName.toString() }.toList() }
            .mapNotNull { name -> RfCardPhone.cardOf(name)?.let { it to Files.readAllBytes(folder.resolve(name)) } }
            .toMap()
        val scan = Files.readAllBytes(root.resolve("rffe_scan.dat"))
        val choice = RfCardDonor.choose("0542", cards.getValue("0542"), cards, null, scan, ulCa = true, lowerMimo = true, endc = true)
        val merged = choice.merged!!.result
        val summary = merged.summary!!
        assertEquals("0850", choice.best!!.card)
        assertEquals(132 to 761, summary.lteBefore to summary.lteAfter)
        assertEquals(64 to 434, summary.endc!!.endcBefore to summary.endc!!.endcAfter)
        assertEquals(emptyList<String>(), merged.missingTargets)
        assertEquals(EVERY_COMBO_SHA256, sha256Hex(merged.efsRes!!))
        // It holds more than the build of the twelve targets (184 LTE, 223 EN-DC; 186 / 238 before rows that give two bands one
        // receiver were left out, 2026-12-16).
        val twelve = RfCardInspect.contents(Files.readAllBytes(root.resolve("expected/0542_0_res_merged.dat")))
        val every = RfCardInspect.contents(merged.efsRes!!)
        assertTrue(every.lte.size > twelve.lte.size && every.endc.size > twelve.endc.size)
        (choice.ranked + choice.merged!!).forEach { assertNoFailedEndc(it.result) }
    }

    @Test
    fun withB28AndUlCaThePhonesScanStillGives0552() {
        // The view's defaults (the six plus the B28 combos, UL CA on). 0552 still has the best RFFE match, and its
        // build is res_twca_routes.py --ul-ca's, the same file as with 0550 (EFS layout SHA-256 from the Python run).
        val root = fixtures()
        val folder = root.resolve("mbn")
        val cards = Files.list(folder).use { stream -> stream.map { it.fileName.toString() }.toList() }
            .mapNotNull { name -> RfCardPhone.cardOf(name)?.let { it to Files.readAllBytes(folder.resolve(name)) } }
            .toMap()
        val scan = Files.readAllBytes(root.resolve("rffe_scan.dat"))
        val choice = RfCardDonor.choose("0542", cards.getValue("0542"), cards, RfCardGenerator.ORIGINAL_TARGETS + RfCardGenerator.B28_TARGETS, scan, ulCa = true)
        assertEquals(listOf("0552", "0550", "0551"), choice.ranked.filter { it.result.accepted }.map { it.card })
        assertEquals("f0011eb350d212a2da6243eb5000f794af5932a5e14b449f3504c094d2cccd12", sha256Hex(choice.best!!.result.efsRes!!))
    }

    @Test
    fun aScanThatDoesNotParseFallsBackToTheDescriptorOrder() {
        val folder = fixtures().resolve("mbn")
        val cards = listOf("0542", "0550", "0551", "0552").associateWith { Files.readAllBytes(folder.resolve("rf_config_${it}_0_0.mbn")) }
        val choice = RfCardDonor.choose("0542", cards.getValue("0542"), cards, RfCardGenerator.ORIGINAL_TARGETS, ByteArray(8))
        assertEquals("short rffe_scan.dat", choice.scanProblem)
        assertEquals(listOf("0550", "0551", "0552"), choice.ranked.map { it.card })
        val unread = RfCardDonor.choose("0542", cards.getValue("0542"), cards, RfCardGenerator.ORIGINAL_TARGETS, null, "EFS read refused")
        assertEquals("EFS read refused", unread.scanProblem)
        assertEquals("0550", unread.best!!.card)
    }

    @Test
    fun noAcceptedDonorMeansNoChoice() {
        val choice = RfCardDonor.choose("0542", byteArrayOf(1), mapOf("0542" to byteArrayOf(1), "0550" to byteArrayOf(2)), RfCardGenerator.ORIGINAL_TARGETS)
        assertNull(choice.best)
        assertNull(choice.merged)
        assertEquals(listOf("0550"), choice.ranked.map { it.card })
    }

    @Test
    fun cardIdsComeFromTheFileNames() {
        assertEquals("0542", RfCardPhone.cardOf("/vendor/firmware_mnt/image/modem_pr/mcfg/configs/mcfg_ddr/rf/rf_config_0542_0_0.mbn"))
        assertEquals("0542", RfCardPhone.cardOf("rf_config_0542_0_0.mbn"))
        assertNull(RfCardPhone.cardOf("/x/rf_config_0542_1_0.mbn"))
        assertNull(RfCardPhone.cardOf("/x/mcfg_sw.mbn"))
        assertEquals("0650", RfCardPhone.cardOf("/x/rf_config_0650_0_0_0173.mbn"))
        assertEquals("0173", RfCardPhone.versionOf("/x/rf_config_0650_0_0_0173.mbn"))
        assertEquals("", RfCardPhone.versionOf("rf_config_0542_0_0.mbn"))
        assertNull(RfCardPhone.cardOf("/x/rf_static_1263_00_00_0173.mbn"))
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
        assertEquals(listOf("/vendor/firmware_mnt/a/rf_config_0542_0_0.mbn"), cards["0542"])
    }

    /** Runs the app's listing with sh against a copy of the mounts below [root]. */
    private fun listed(root: java.io.File, vararg files: String): List<String> {
        // The script is the phone's: it wants sh and paths as a phone has them, which a Windows computer has not.
        org.junit.Assume.assumeFalse("needs sh and Unix paths", System.getProperty("os.name").orEmpty().startsWith("Windows"))
        for (file in files) java.io.File(root, file).apply { parentFile!!.mkdirs(); writeText("x") }
        val script = RfCardPhone.listScript(RfCardPhone.CARD_DIR, "rf_config_*_0_0*.mbn", "-name 'rf_config_*_0_0*.mbn'")
        val process = ProcessBuilder("sh", "-c", script.replace("/vendor/", "$root/vendor/")).start()
        val out = process.inputStream.bufferedReader().readText()
        process.waitFor()
        return RfCardPhone.parseListing(out).values.flatten().map { it.removePrefix("$root/") }
    }

    @Test
    fun theCardsAreFoundOnEitherMount() {
        val dir = RfCardPhone.CARD_DIR
        val roots = List(4) { java.nio.file.Files.createTempDirectory("mounts").toFile() }
        try {
            // OnePlus: one modem partition. myron: /vendor/firmware_mnt has no card, /vendor/modem_firmware has them.
            val onePlus = "vendor/firmware_mnt/$dir/rf_config_0542_0_0.mbn"
            assertEquals(listOf(onePlus), listed(roots[0], onePlus))
            val myron = "vendor/modem_firmware/$dir/rf_config_1315_0_0.mbn"
            assertEquals(listOf(myron), listed(roots[1], "vendor/firmware_mnt/image/widevine.mbn", myron))
            // Another folder: searched for. No card at all: an empty list.
            val elsewhere = "vendor/modem_firmware/other/rf_config_1316_0_0.mbn"
            assertEquals(listOf(elsewhere), listed(roots[2], elsewhere))
            assertEquals(emptyList<String>(), listed(roots[3], "vendor/firmware_mnt/image/widevine.mbn"))
        } finally {
            roots.forEach { it.deleteRecursively() }
        }
    }

    @Test
    fun aListingKeepsEveryVersionOfACard() {
        val listing = """
            /x/rf/rf_config_0650_0_0_0173.mbn
            /x/rf/rf_config_0650_0_0_0170.mbn
            /x/rf/rf_config_0601_0_0_0170.mbn
            /x/rf/rf_static_1263_00_00_0173.mbn
        """.trimIndent()
        val cards = RfCardPhone.parseListing(listing)
        assertEquals(listOf("0601", "0650"), cards.keys.toList())
        assertEquals(listOf("/x/rf/rf_config_0650_0_0_0170.mbn", "/x/rf/rf_config_0650_0_0_0173.mbn"), cards["0650"])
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
