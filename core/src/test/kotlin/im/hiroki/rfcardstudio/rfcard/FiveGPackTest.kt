package im.hiroki.rfcardstudio.rfcard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
