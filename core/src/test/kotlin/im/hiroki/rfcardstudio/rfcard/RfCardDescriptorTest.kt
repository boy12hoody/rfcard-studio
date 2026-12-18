package im.hiroki.rfcardstudio.rfcard

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The two route descriptor layouts ([RfDescriptor]). The 10-byte one was read off the SM8975 cards; what holds it is
 * that every stock combo record of a card finds its own route row with these fields, as on the 12-byte cards.
 *
 * The firmware checks take card folders from RFCARD_LAYOUT (comma separated, each searched below it for
 * rf_config_*.mbn) and skip when it is not set:
 *
 *     RFCARD_LAYOUT=<PYB110 modem>,<PLR110 modem> ./gradlew :app:testDebugUnitTest --tests '*RfCardDescriptorTest*'
 */
class RfCardDescriptorTest {

    private fun hex(text: String): ByteArray = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun theTwoLayoutsGiveTheSameFields() {
        // B3 UL at 2RX, 20 MHz each way: a 12-byte descriptor of card 0601 (PLR110) and a 10-byte one of 0601 (PYB110).
        val legacy = hex("0e00120901 00c800c8000101".replace(" ", ""))
        val ki = hex("0e001201c800c8004101")
        for (d in listOf(legacy, ki)) {
            assertEquals(3, RfDescriptor.band(d))
            assertTrue(RfDescriptor.hasUl(d))
            assertEquals(RfCardEndc.LTE_TECH, RfDescriptor.tech(d))
            assertEquals(2, RfDescriptor.rxLayers(d))
            assertEquals(0x12, RfDescriptor.mimo(d))
            assertEquals(200, RfDescriptor.ulBandwidth(d))
            assertEquals(200, RfDescriptor.dlBandwidth(d))
            assertEquals(1, RfDescriptor.dlClass(d))
            assertFalse(RfDescriptor.contiguousNr(d))
        }
        assertEquals(descriptorSignature(legacy), descriptorSignature(ki))
        // B41 DL-only at 4RX, class C (40 MHz), and its 2RX twin.
        val b41 = hex("a40004090000900140 03".replace(" ", ""))
        assertEquals(41, RfDescriptor.band(b41))
        assertFalse(RfDescriptor.hasUl(b41))
        assertEquals(4, RfDescriptor.rxLayers(b41))
        assertEquals(0x22, RfDescriptor.mimo(b41))
        assertEquals(400, RfDescriptor.dlBandwidth(b41))
        assertEquals(3, RfDescriptor.dlClass(b41))
        assertArrayEquals(hex("a40002090000900140 03".replace(" ", "")), RfDescriptor.atTwoLayers(b41))
        // n1 at 1RX with UL, next to n75 (myron's card 1315): bits 0-2 are the technology, bits 3-7 the layers.
        val n1 = hex("06000f090100900190010101")
        assertEquals(1, RfDescriptor.band(n1))
        assertEquals(RfCardEndc.NR_TECH, RfDescriptor.tech(n1))
        assertEquals(1, RfDescriptor.rxLayers(n1))
        assertFalse(RfDescriptor.contiguousNr(n1))
        // n78 class D on three contiguous carriers (5.65), and n78 on one.
        assertTrue(RfDescriptor.contiguousNr(hex("3a019402e803b80be104")))
        assertEquals(RfCardEndc.NR_TECH, RfDescriptor.tech(hex("3a011401e803e803e101")))
        assertFalse(RfDescriptor.contiguousNr(hex("3a011401e803e803e101")))
        assertEquals(78, RfDescriptor.band(hex("3a011401e803e803e101")))
    }

    /**
     * Card files below each RFCARD_LAYOUT folder, every version, as RES. A stub (SM8975 ships 0650, 0651 and 0660 also
     * as _0170 files without a combo or a route) does not read and is left out.
     */
    private fun firmwareCards(): Map<String, List<Pair<File, ByteArray>>> {
        val roots = System.getenv("RFCARD_LAYOUT").orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        assumeTrue("RFCARD_LAYOUT is not set; the firmware layout checks skip", roots.isNotEmpty())
        return roots.associateWith { root ->
            File(root).walkTopDown().filter { it.isFile && RfCardPhone.cardOf(it.name) != null }.sortedBy { it.name }
                .mapNotNull { file -> runCatching { file to readCard(file.readBytes()).raw }.getOrNull() }.toList()
        }
    }

    /**
     * The stock LTE CA records find a route row of their own card: the record's components (band, UL, MIMO from the
     * antennas, bandwidth from the class) against the row's descriptors; a UL CA record with UL read from the bandwidth
     * ([looseSignature]), as [ulCaRows] does. Not all of them do on the 12-byte cards either (class C records whose row
     * is two class A carriers, for one): PLR110 matches 92–100 % of the records it can sign, PYB110 93–100 %. Read with
     * a wrong layout nothing would match, so each card must match at least 85 %.
     */
    @Test
    fun everyStockLteRecordFindsItsRow() {
        val report = StringBuilder()
        var failures = 0
        for ((root, files) in firmwareCards()) {
            for ((file, raw) in files) {
                val records = rrcRecords(raw)
                if (records.isEmpty()) continue
                val route = routeIndex(raw)
                val loose = HashMap<Pair<Int, List<RouteSignature>>, Int>()
                for ((number, table) in route.rows) {
                    for (row in table) {
                        val key = number to row.dropLast(1).map { looseSignature(route.descriptors[route.mappings[it].first].bytes) }.sorted()
                        loose[key] = (loose[key] ?: 0) + 1
                    }
                }
                var found = 0
                var unsupported = 0
                val missing = ArrayList<String>()
                for (record in records) {
                    val parts = components(record.bytes)
                    val number = TABLE_FOR_COMPONENTS.getValue(parts.size)
                    val signature = try {
                        parts.map(::componentSignature).sorted()
                    } catch (_: IllegalArgumentException) {
                        unsupported++
                        continue
                    }
                    val hits = route.index[number to signature].orEmpty().size +
                        if (ulComponents(record.bytes) >= 2) loose[number to signature] ?: 0 else 0
                    if (hits > 0) found++ else missing.add(lteExpression(record.bytes))
                }
                val size = route.descriptors.first().bytes.size
                report.appendLine("${file.name} ($size-byte): LTE ${records.size}, matched $found, unsupported class/MIMO $unsupported, no row ${missing.size} ${missing.take(3)}")
                if (found < 0.85 * (found + missing.size)) failures++
            }
            report.appendLine("-- $root")
        }
        println(report)
        assertEquals("cards whose LTE records do not find their rows:\n$report", 0, failures)
    }

    /**
     * The stock EN-DC records the generator could take find an EN-DC route row of their own card ([RfCardEndc.ownRowMatches]).
     * PLR110 matches 80–100 % (the rest: two carriers of one band, B8 class B), PYB110 79–100 %; at least 75 % each.
     */
    @Test
    fun everyStockEndcRecordFindsItsRow() {
        val report = StringBuilder()
        var failures = 0
        for ((root, files) in firmwareCards()) {
            for ((file, raw) in files) {
                val matches = RfCardEndc.ownRowMatches(raw)
                if (matches.isEmpty()) continue
                val missing = matches.filter { it.second == 0 }.map { it.first }
                report.appendLine("${file.name}: EN-DC ${matches.size}, no row ${missing.size} ${missing.take(3)}")
                if (matches.size - missing.size < 0.75 * matches.size) failures++
            }
            report.appendLine("-- $root")
        }
        println(report)
        assertEquals("cards whose EN-DC records do not find their rows:\n$report", 0, failures)
    }

    /** Every route table of every card is in the band order the modem's search needs ([bandOrderInversions]). */
    @Test
    fun everyStockRouteTableIsInBandOrder() {
        val out = ArrayList<String>()
        for ((_, files) in firmwareCards()) {
            for ((file, raw) in files) {
                if (rrcRecords(raw).isEmpty()) continue
                val tables = routeNodeTables(raw)
                for ((number, table) in routeFields(raw)) {
                    val inversions = bandOrderInversions(table, tables.descriptors, tables.mappings)
                    if (inversions.isNotEmpty()) out.add("${file.name} field $number: ${inversions.size} rows out of order")
                }
            }
        }
        assertTrue(out.joinToString("\n"), out.isEmpty())
    }
}
