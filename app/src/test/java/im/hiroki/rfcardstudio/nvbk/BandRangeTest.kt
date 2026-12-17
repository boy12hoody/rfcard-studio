package im.hiroki.rfcardstudio.nvbk

import im.hiroki.rfcardstudio.rfcard.putU32le
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BandRangeTest {
    private fun item(vararg values: Int) = ByteArray(40).also { out -> values.forEachIndexed { i, v -> putU32le(out, 4 * i, v.toLong()) } }

    @Test
    fun readsAndTakesOutOneBand() {
        val one = item(1, 28, 9210, 9510)
        assertEquals(BandRange.Entry(28, 9210, 9510), BandRange.limit(one))
        assertArrayEquals(ByteArray(40), BandRange.without(one))
        // The other bands' limits stay, moved up.
        assertArrayEquals(item(1, 40, 38650, 39450), BandRange.without(item(3, 28, 9210, 9510, 40, 38650, 39450, 28, 9600, 9659)))
        assertArrayEquals(item(1, 40, 38650, 39450), BandRange.without(item(1, 40, 38650, 39450)))
    }

    @Test
    fun noLimitWhereThereIsNone() {
        assertNull(BandRange.limit(null))
        assertNull(BandRange.limit(ByteArray(40)))
        assertNull(BandRange.limit(item(1, 40, 38650, 39450)))
        assertNull(BandRange.limit(ByteArray(8)))
        assertNull(BandRange.limit(item(9, 28, 9210, 9510)))
    }
}
