package im.hiroki.rfcardstudio.rfcard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [PllSharing] and the LNA inputs of a new resource, with the OnePlus 15's 0305 as it crashed (2026-12-20). */
class PllSharingTest {
    private fun resource(devices: Int, plls: Int, rx: List<Int>, tx: Int? = null): List<Int> {
        val values = MutableList(18) { 255 }
        values[0] = devices
        values[1] = plls
        rx.forEachIndexed { i, path -> setSlotPath(values, RX_SLOTS.first + 2 * i, path) }
        tx?.let { setSlotPath(values, TX_SLOTS.first, it) }
        return values
    }

    private val b3 = resource(0x43, 0x33, listOf(220, 222, 226, 230), 234)
    private val b1 = resource(0x87, 0x55, listOf(150, 154, 156, 162))
    private val b1Apart = resource(0x65, 0x44, listOf(150, 154, 156, 162))
    private val b7 = resource(0x65, 0x44, listOf(291, 301, 661, 663))

    private fun lte(vararg parts: Pair<Int, List<Int>>) = parts.map { (band, values) -> (RfCardEndc.LTE_TECH to band) to listOf(values) }

    @Test
    fun twoCarriersOfOneBandShareAPllOnlyWhenNoneIsFree() {
        val rule = PllSharing()
        assertTrue(rule.refuses(lte(3 to b3, 1 to b1, 1 to b1)))
        assertTrue(rule.refuses(lte(1 to b1, 1 to b1)))
        assertFalse(rule.refuses(lte(3 to b3, 1 to b1, 1 to b1Apart)))
        assertFalse(rule.refuses(lte(3 to b3, 7 to b7, 1 to b1, 1 to b1)))
        assertFalse(rule.refuses(lte(3 to b3, 1 to b1)))
    }

    @Test
    fun aShapeTheBaseCardSharesInIsLetThrough() {
        val rule = PllSharing()
        rule.learn(lte(41 to b3, 41 to b1, 41 to b1))
        assertFalse(rule.refuses(lte(66 to b3, 66 to b1, 66 to b1)))
        assertTrue(rule.refuses(lte(3 to b3, 1 to b1, 1 to b1)))
    }

    /** A base that routes B3 + B1 and has the B1 resources [own], and a donor with 3A-1A-1A on a PLL each. */
    private fun translate(own: List<List<Int>>): ResourceTranslator.Translation {
        fun d(code: Int) = ByteKey(ByteArray(12).also { it[0] = code.toByte(); it[2] = 0x22 })
        val descriptors = listOf(d(3 * 4 + 2), d(1 * 4))
        val resources = listOf(b3) + own
        val mappings = listOf(0 to 0) + own.indices.map { 1 to it + 1 }
        val rows = mapOf(38 to own.indices.map { listOf(0, it + 1, 8191) })
        val donor = listOf(b3, b1, b1Apart)
        return ResourceTranslator(
            resources, descriptors, listOf(0 to 0, 1 to 1, 1 to 2), donor, descriptors, mappings, rows,
            mapOf(38 to listOf(listOf(0, 1, 8191), listOf(0, 2, 8191))), emptyMap(),
        ).translate(listOf(0, 1, 2, 8191))
    }

    /** B7 at 4RX from a donor, for a base whose own B7 is 2RX on 291, 301 and on 661, 663. */
    private fun fourAntennas(lna: Map<Int, Set<Pair<Int, Int>>>): ResourceTranslator.Translation {
        fun d(mimo: Int, last: Int = 0) = ByteKey(ByteArray(12).also { it[0] = 28; it[2] = mimo.toByte(); it[11] = last.toByte() })
        val base = listOf(resource(0xF3, 0xF3, listOf(291, 301)), resource(0xF4, 0xF3, listOf(661, 663)))
        val third = resource(0xF4, 0xF3, listOf(12, 13))
        val donor = listOf(resource(0xF3, 0xF3, listOf(10, 11)), third, resource(0x43, 0x33, listOf(10, 11, 12, 13)))
        val rows = mapOf(36 to listOf(listOf(0, 8191), listOf(1, 8191)))
        return ResourceTranslator(
            base, listOf(d(0x12), d(0x12, 1), d(0x22)), listOf(0 to 0, 1 to 1, 2 to 2), donor,
            listOf(d(0x12), d(0x12, 1)), listOf(0 to 0, 1 to 1), rows, rows, lna,
        ).translate(listOf(2, 8191))
    }

    @Test
    fun twoAntennasAreNotTakenForFour() {
        val inputs = mapOf(291 to setOf(70 to 2), 301 to setOf(74 to 13), 661 to setOf(70 to 2), 663 to setOf(74 to 13))
        assertNull(fourAntennas(inputs).picks)
        val apart = fourAntennas(inputs + mapOf(661 to setOf(71 to 3), 663 to setOf(71 to 10)))
        assertEquals(listOf(291, 301, 661, 663), resourcePaths(apart.picks!!.single().values!!))
    }

    @Test
    fun theTranslatorTakesAnotherResourceOrLeavesTheRowOut() {
        val values = translate(listOf(b1, b1Apart)).picks!!.map { it.index }
        assertEquals(0, values[0])
        assertEquals(setOf(1, 2), values.drop(1).toSet())
        val only = translate(listOf(b1))
        assertNull(only.picks)
        assertEquals(LeftOut.SHARED, LeftOut.of(only.reason!!))
        assertEquals(LeftOut.SHARED, LeftOut.of("carriers of one band share a PLL while another is free"))
    }
}
