package im.hiroki.rfcardstudio.rfcard

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/** The combos that come with the app ([FiveGPack]); CardSetVerifyTest with RFCARD_VERIFY_MORE builds with them. */
class FiveGPackTest {

    private val pack = FiveGPack.parse(File("../app/src/main/assets/${FiveGPack.ASSET}").readText())

    @Test
    fun everyCardComesOutAsThePythonToolReadsIt() {
        assertEquals("POCO F8 Ultra / Redmi K90 Pro Max", pack.name)
        assertEquals(34, pack.ids.size)
        val cards = pack.cards()
        assertEquals(pack.ids, cards.keys.toList())
        val sha = MessageDigest.getInstance("SHA-256")
        cards.values.forEach(sha::update)
        // five_g_pack.py read_pack's RES of every card, one after the other.
        assertEquals("606c517ebc9c8fe167fc109c1274edb6f5aea59c6944de56d653e274dea1466d", sha.digest().joinToString("") { "%02x".format(it) })
    }

    @Test
    fun theGeneratorReadsThem() {
        for ((card, raw) in pack.cards()) {
            assertFalse(card, RfCardMbn.isMbn(raw))
            val routes = RfCardEndc.Card(raw)
            assertTrue(card, routes.rows.values.flatten().all { row -> routes.components(row).size == row.size - 1 })
            assertEquals(card, RfCardEndc.endcCount(raw), RfCardEndc.recordNames(raw).size)
            assertTrue(card, RfCardNrca.nrcaCount(raw) > 0)
        }
    }

    /**
     * With fiveGNewBandsOnly (the baseline of the app's test of the built-in combos) the pack leaves what the phone's own cards give as it
     * is: every record and band group of the build without it stands, in order, with no band group more, and a record
     * it adds is of bands that build has no record of. The OnePlus 13's 0542 with three of its donors, as the fixture
     * tests build it.
     */
    @Test
    fun withAChinaSimTheyAddOnlyBandsThePhonesCardsDoNotCombine() {
        val configured = System.getenv("RFCARD_FIXTURES").orEmpty().trim()
        assumeTrue("RFCARD_FIXTURES is not set; the rfcard fixture tests skip", configured.isNotEmpty())
        fun card(id: String) = File(configured, "mbn-all/rf_config_${id}_0_0.mbn").readBytes()
        val donors = listOf("0850", "0550", "0680").map { it to card(it) }
        fun build(fiveGOnly: List<Pair<String, ByteArray>>, newBandsOnly: Boolean = false) = RfCardGenerator.generate(
            card("0542"), donors, null, ulCa = true, lowerMimo = true, endc = true, nrca = true,
            fiveGOnly = fiveGOnly, fiveGNewBandsOnly = newBandsOnly,
        ).also { assertTrue(it.rejections.toString(), it.accepted) }
        val more = pack.cards().toList()
        val without = build(emptyList())
        val whole = build(more)
        val new = build(more, newBandsOnly = true)
        assertArrayEquals("the switch alone, without a card of another phone, changes nothing", without.efsRes, build(emptyList(), newBandsOnly = true).efsRes)
        for (nrca in listOf(false, true)) {
            val numbers = if (nrca) RfCardEndc.NRCA_RRC else RfCardEndc.ENDC_RRC
            fun records(raw: ByteArray) = RfCardEndc.Rrc(field(protobufFields(raw), 7).valueBytes, numbers).let { rrc -> rrc.refs.indices.map(rrc::record) }
            val before = RfCardEndc.own(without.raw!!, nrca)
            val old = records(without.raw!!)
            val kept = records(new.raw!!)
            assertEquals("the phone's own records stand", old, kept.take(old.size))
            assertEquals("no band group more", before.groups, RfCardEndc.own(new.raw!!, nrca).groups)
            val added = kept.drop(old.size)
            assertTrue("a record of bands the phone's cards combine", added.none { RfCardEndc.bandSet(it.first) in before.bandSets })
            assertTrue("fewer than the whole pack gives", added.size < records(whole.raw!!).size - old.size)
            if (!nrca) assertTrue("the pack has EN-DC of bands 0542's cards do not combine", added.isNotEmpty())
        }
        assertTrue("the whole pack brings band groups of its own", RfCardEndc.own(whole.raw!!).groups.size > RfCardEndc.own(without.raw!!).groups.size)
    }

    @Test
    fun theyAreForOtherPhonesOfTheSameLayout() {
        val legacy = pack.cards().getValue("1315")
        assertTrue(pack.fits(setOf("0542", "0543"), legacy))
        assertFalse("the phone they are from", pack.fits(setOf("1315"), legacy))
        // SM8975: the same tables with one 10-byte descriptor.
        val field6 = byteArrayOf(0x0A, 10) + ByteArray(10) + byteArrayOf(0x10, 1, 0x1A, 0, 0x20, 0)
        assertFalse("10-byte descriptors", pack.fits(setOf("0601"), byteArrayOf(0x32, field6.size.toByte()) + field6))
    }
}
