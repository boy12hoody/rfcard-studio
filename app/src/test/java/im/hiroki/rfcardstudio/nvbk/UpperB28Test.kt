package im.hiroki.rfcardstudio.nvbk

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UpperB28Test {
    /** The file the modem read as "1 blacklisted freq" on 2026-12-17. */
    private val twm = byteArrayOf(0x58, 0x25, 0, 0)

    @Test
    fun writesWhatTheModemRead() {
        assertArrayEquals(twm, UpperB28.merge(null, listOf(9560)))
        assertEquals(listOf(9560), UpperB28.read(twm))
        assertEquals(emptyList<Int>(), UpperB28.read(null))
        assertThrows(IllegalArgumentException::class.java) { UpperB28.read(ByteArray(6)) }
    }

    @Test
    fun keepsEntriesThatAreNotItsOwn() {
        // 1550 and 9310 (B3, B28's lower half) were there before.
        val before = UpperB28.merge(UpperB28.merge(null, listOf(1550, 9310, 9460)), listOf(9560))
        assertEquals(listOf(1550, 9310, 9560), UpperB28.read(before))
        assertEquals(listOf(1550, 9310), UpperB28.read(UpperB28.merge(before, emptyList())))
        assertNull(UpperB28.merge(twm, emptyList()))
    }

    @Test
    fun takesOnlyUpperHalfChannels() {
        assertEquals(listOf(9435, 9560), UpperB28.parse(" 9560, 9435，9560 "))
        assertEquals(emptyList<Int>(), UpperB28.parse(""))
        assertNull(UpperB28.parse("9310"))
        assertNull(UpperB28.parse("956"))
        assertNull(UpperB28.parse("99999999999"))
        assertNull(UpperB28.parse((9400..9408).joinToString()))
        assertEquals(listOf(9560, 9600), UpperB28.parse(UpperB28.text(listOf(9560, 9600))))
    }

    @Test
    fun oneListForBothSlots() {
        // The OnePlus 13 on 2026-12-17: written by hand for slot 1 alone.
        assertFalse(UpperB28.channels(listOf(9560), mapOf(0 to twm, 1 to null)).written)
        assertTrue(UpperB28.channels(listOf(9560), mapOf(0 to twm, 1 to twm)).written)
        // Another entry in a file does not count.
        assertTrue(UpperB28.channels(listOf(9560), mapOf(0 to UpperB28.merge(null, listOf(1550, 9560)), 1 to twm)).written)
        assertFalse(UpperB28.channels(listOf(9435, 9560), mapOf(0 to twm, 1 to twm)).written)
        assertTrue(UpperB28.channels(emptyList(), emptyMap()).written)
        // Allowed as the main carrier: the files are to hold none of them.
        assertFalse(UpperB28.channels(listOf(9560), mapOf(0 to twm, 1 to twm), main = true).written)
        assertTrue(UpperB28.channels(listOf(9560), mapOf(0 to null, 1 to UpperB28.merge(null, listOf(1550))), main = true).written)
        assertEquals(emptyList<Int>(), UpperB28.channels(listOf(9560), emptyMap(), main = true).listed)
        assertEquals(listOf(9560), UpperB28.channels(listOf(9560), emptyMap()).listed)
    }

    @Test
    fun knowsTaiwanWhicheverOperatorIsIn() {
        assertEquals(listOf(9560), UpperB28.known("46692,46601"))
        assertEquals(listOf(9560), UpperB28.known(",46697"))
        assertEquals(emptyList<Int>(), UpperB28.known("20801"))
        assertEquals(emptyList<Int>(), UpperB28.known(","))
        assertEquals(emptyList<Int>(), UpperB28.known(null))
    }

    @Test
    fun oneFileForEachSlot() {
        assertEquals("/nv/item_files/modem/lte/rrc/efs/blacklist_freq_list", UpperB28.path(0))
        assertEquals("/nv/item_files/modem/lte/rrc/efs/blacklist_freq_list_Subscription01", UpperB28.path(1))
    }
}
