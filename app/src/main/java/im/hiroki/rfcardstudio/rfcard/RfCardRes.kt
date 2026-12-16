package im.hiroki.rfcardstudio.rfcard

import java.security.MessageDigest

/**
 * The RES side of an RF card: the RRC combo table, the route tables, the route node tables, and the signature
 * matching the combo generator uses. Ported from qcom-rfcard-efs-override (GPL-3.0): tools/res_cht5cc.py
 * (read_card, lte_expression, simple_lte, components), tools/res_route_tables.py (TABLES, route_fields),
 * tools/res_target_summary.py (CC) and tools/res_twca_routes.py (field, route_node_tables, rrc_records,
 * descriptor_signature, component_signature, route_index, canonical_row, match_targets).
 *
 * RES is a schema-less protobuf (the port's docs/findings.md §3):
 * - top-level field 7 is the RRC message; its field 3 packs 50-byte LTE combo records, its field 7 counts them;
 * - field 5 holds the route tables, field 36/38/40/42/44 for combos with 1–5 RRC band components; rows are
 *   uint16 route IDs ending in a terminator (0x1fff / 0x3fff);
 * - field 6 holds the route nodes: 12-byte descriptors (10 on SM8975, [RfDescriptor]; field 1, count in field 2) and
 *   4-byte mappings, two uint16 descriptor indexes each (field 3, count in field 4). A route ID indexes the mapping
 *   table.
 */

/** Bytes compared by content, usable as a map key (Python compares and hashes `bytes` by value). */
class ByteKey(val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean = other is ByteKey && bytes.contentEquals(other.bytes)
    override fun hashCode(): Int = bytes.contentHashCode()
    override fun toString(): String = bytes.toHex()
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

internal fun sha256Hex(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data).toHex()

/** LTE combo record size (res_cht5cc.py read_card / res_twca_routes.py rrc_records: `packed[pos:pos + 50]`). */
const val LTE_RECORD_SIZE = 50

/** Bandwidth class letter → CC count (res_target_summary.py CC). */
private val CC = mapOf(
    'A' to 1, 'B' to 2, 'C' to 2, 'D' to 3, 'E' to 4, 'F' to 5,
    'G' to 2, 'H' to 3, 'I' to 4, 'J' to 5, 'K' to 6,
    'L' to 2, 'M' to 3, 'N' to 4, 'O' to 5,
)

/** The class letter of a numeric bandwidth class (res_cht5cc.py lte_expression: `chr(64 + cls)`). */
private fun classLetter(cls: Int): Char = (64 + cls).toChar()

/** An RF card's RES as res_cht5cc.py read_card returns it. */
class CardRes(
    /** The MCFG segment and its parts (res_roundtrip.py parse_segment), kept for the segment round trip. */
    val segment: ByteArray,
    val parsed: RfCardMbn.Segment,
    /** The Large-EFS item carrying `/rfc/XXXX_0_res.dat`. */
    val item: RfCardMbn.Item,
    /** The res DAT as stored in the MBN: `07 <meta:1> <raw_size:u32> <zlib>`. */
    val dat: ByteArray,
    /** The decompressed RES protobuf. */
    val raw: ByteArray,
    /** The RRC message: the payload of top-level field 7. */
    val rrcRaw: ByteArray,
    /** The LTE combo records, `count` of them (RRC field 7). */
    val records: List<ByteKey>,
)

/** res_twca_routes.py field(): exactly one field with this number, or fail. */
internal fun field(entries: List<PbField>, number: Int): PbField {
    val matches = entries.filter { it.number == number }
    if (matches.size != 1) throw IllegalArgumentException("expected one field $number, found ${matches.size}")
    return matches[0]
}

/** Splits a packed LTE table into its first [count] 50-byte records (read_card / rrc_records). */
private fun lteRecords(packed: ByteArray, count: Long): List<ByteKey> {
    val chunks = ArrayList<ByteArray>()
    var pos = 0
    while (pos < packed.size) {
        chunks.add(packed.copyOfRange(pos, minOf(pos + LTE_RECORD_SIZE, packed.size)))
        pos += LTE_RECORD_SIZE
    }
    if (chunks.size < count || chunks.take(count.toInt()).any { it.size != LTE_RECORD_SIZE }) {
        throw IllegalArgumentException("invalid LTE table")
    }
    return chunks.take(count.toInt()).map(::ByteKey)
}

/**
 * Reads the RES out of an RF card MBN (res_cht5cc.py read_card): the first item whose path ends in "_res.dat",
 * decompressed; top-level field 7 taken positionally (`protobuf_fields(raw)[6]`) and checked to be the
 * length-delimited field 7, as Python does.
 */
fun readCard(mbn: ByteArray): CardRes {
    val segment = RfCardMbn.mcfgSegment(mbn)
    val parsed = RfCardMbn.parseSegment(segment)
    val item = parsed.items.firstOrNull { it.path?.endsWith("_res.dat") == true }
        ?: throw IllegalArgumentException("no _res.dat item in the MBN")
    val dat = requireNotNull(item.data)
    val raw = RfCardZlib.decompress(dat, 6) // read_card: zlib.decompress(dat[6:])
    val top = protobufFields(raw)
    val rrc = top.getOrNull(6) ?: throw IllegalArgumentException("RES field 7 is not the RRC message")
    if (rrc.number != 7 || rrc.wire != 2) throw IllegalArgumentException("RES field 7 is not the RRC message")
    val rrcRaw = rrc.valueBytes
    val fields = protobufFields(rrcRaw)
    val lte = fields.firstOrNull { it.number == 3 } ?: throw IllegalArgumentException("RRC field 3 is missing")
    val count = fields.firstOrNull { it.number == 7 } ?: throw IllegalArgumentException("RRC field 7 is missing")
    if (count.wire != 0) throw IllegalArgumentException("LTE count is not a varint")
    return CardRes(segment, parsed, item, dat, raw, rrcRaw, lteRecords(lte.valueBytes, count.valueVarint))
}

/**
 * One 8-byte component of a combo record (res_cht5cc.py components / lte_expression: struct "<HBBBBB" at
 * offset 2 + index * 8, six slots, band 0 = empty).
 */
data class RrcComponent(
    val band: Int,
    val dlClass: Int,
    val dlAnt: Int,
    val ulClass: Int,
    val ulAnt: Int,
    val qam: Int,
)

private fun rrcSlot(record: ByteArray, index: Int): RrcComponent {
    val offset = 2 + index * 8
    fun b(k: Int) = record[offset + k].toInt() and 0xFF
    return RrcComponent(u16le(record, offset), b(2), b(3), b(4), b(5), b(6))
}

/** The non-empty components of a combo record (res_cht5cc.py components). */
fun components(record: ByteArray): List<RrcComponent> =
    (0 until 6).map { rrcSlot(record, it) }.filter { it.band != 0 }

/**
 * (UL class, UL antennas) → the UL QAM index the card's own [records] use, for those with only one (res_twca_routes.py
 * ul_qam_indexes). Byte 6 of a component is an index of the card's own: 0542 and 0850 write 1 on every class A UL and
 * 3 on class C, the 055x and 068x cards 2 and 5. A donor record therefore takes the base card's index; left as they
 * are, one sub-variant from two donors would also look like two.
 */
internal fun ulQamIndexes(records: List<ByteKey>): Map<Pair<Int, Int>, Int> {
    val seen = LinkedHashMap<Pair<Int, Int>, MutableSet<Int>>()
    for (record in records) for (c in components(record.bytes)) {
        if (c.ulClass != 0) seen.getOrPut(c.ulClass to c.ulAnt) { HashSet() }.add(c.qam)
    }
    return seen.filterValues { it.size == 1 }.mapValues { it.value.single() }
}

/** The record with the base card's UL QAM indexes; null when the base has none for one of its ULs (with_base_qam). */
internal fun withBaseQam(record: ByteKey, indexes: Map<Pair<Int, Int>, Int>): ByteKey? {
    val out = record.bytes.copyOf()
    for (i in 0 until 6) {
        val c = rrcSlot(record.bytes, i)
        if (c.band == 0 || c.ulClass == 0) continue
        out[2 + 8 * i + 6] = (indexes[c.ulClass to c.ulAnt] ?: return null).toByte()
    }
    return ByteKey(out)
}

/** The readable form of a combo record (res_cht5cc.py lte_expression): "B41C[8];A[1]+B28A[2]+B3A[3]". */
fun lteExpression(record: ByteArray): String = components(record).joinToString("+") { c ->
    buildString {
        append("B").append(c.band).append(classLetter(c.dlClass)).append("[").append(c.dlAnt).append("]")
        if (c.ulClass != 0) append(";").append(classLetter(c.ulClass)).append("[").append(c.ulAnt).append("]")
    }
}

private val SIMPLE_LTE = Regex("B(\\d+)([A-Z])")

/** The combo key of an expression (res_cht5cc.py simple_lte): "41C-28A-3A" from "B41C[8];A[1]+B28A[2]+B3A[3]". */
fun simpleLte(expression: String): String =
    SIMPLE_LTE.findAll(expression).joinToString("-") { it.groupValues[1] + it.groupValues[2] }

/** Route table field number → row width in bytes (res_route_tables.py TABLES): 36 = 1 component … 44 = 5. */
val ROUTE_TABLES: Map<Int, Int> = linkedMapOf(36 to 4, 38 to 6, 40 to 8, 42 to 10, 44 to 12)

/** Component count → route table field number (res_twca_routes.py TABLE_FOR_COMPONENTS). */
val TABLE_FOR_COMPONENTS: Map<Int, Int> = linkedMapOf(1 to 36, 2 to 38, 3 to 40, 4 to 42, 5 to 44)

/**
 * The route tables inside RES field 5 (res_route_tables.py route_fields): field number → rows of uint16 route
 * IDs, terminator included, in [ROUTE_TABLES] order. Like Python it takes the first field 5 and the first
 * occurrence of each table field. Python also returns per-field occurrence counts, which the generator never
 * reads.
 */
fun routeFields(raw: ByteArray): LinkedHashMap<Int, List<List<Int>>> {
    val field5 = protobufFields(raw).firstOrNull { it.number == 5 }
        ?: throw IllegalArgumentException("RES field 5 is missing")
    val entries = protobufFields(field5.valueBytes)
    val rows = LinkedHashMap<Int, List<List<Int>>>()
    for ((number, width) in ROUTE_TABLES) {
        val payload = entries.firstOrNull { it.number == number }?.valueBytes ?: continue
        if (payload.size % width != 0) throw IllegalArgumentException("field $number is not a multiple of $width")
        rows[number] = (payload.indices step width).map { pos -> List(width / 2) { u16le(payload, pos + it * 2) } }
    }
    return rows
}

/** RES field 6 (res_twca_routes.py route_node_tables). */
class RouteNodeTables(
    /** The payload of field 6, rebuilt with replaceFields. */
    val top6: ByteArray,
    /** 12-byte route descriptors. */
    val descriptors: List<ByteKey>,
    /** Mappings: two uint16 descriptor indexes each. */
    val mappings: List<Pair<Int, Int>>,
)

/** Mapping size (res_twca_routes.py route_node_tables: `count_mappings * 4`). */
const val MAPPING_SIZE = 4

/**
 * The descriptor size of a field 6.1 holding [count] descriptors in [bytes]: 12 up to SM8850 (res_twca_routes.py
 * route_node_tables: `count_descriptors * 12`), 10 on SM8975 ([RfDescriptor]).
 */
fun descriptorSize(bytes: Int, count: Long): Int =
    RfDescriptor.SIZES.firstOrNull { count > 0 && bytes.toLong() == count * it }
        ?: throw IllegalArgumentException("field 6 table sizes do not match their counts")

/** Field 6.1 split into descriptors of [size] bytes. */
internal fun splitDescriptors(bytes: ByteArray, size: Int): List<ByteKey> =
    (bytes.indices step size).map { ByteKey(bytes.copyOfRange(it, it + size)) }

fun routeNodeTables(raw: ByteArray): RouteNodeTables {
    val top6 = field(protobufFields(raw), 6).valueBytes
    val nested = protobufFields(top6)
    val descriptors = field(nested, 1).valueBytes
    val countDescriptors = field(nested, 2).valueVarint
    val mappings = field(nested, 3).valueBytes
    val countMappings = field(nested, 4).valueVarint
    val size = descriptorSize(descriptors.size, countDescriptors)
    if (mappings.size.toLong() != countMappings * MAPPING_SIZE) {
        throw IllegalArgumentException("field 6 table sizes do not match their counts")
    }
    return RouteNodeTables(
        top6,
        splitDescriptors(descriptors, size),
        (mappings.indices step MAPPING_SIZE).map { u16le(mappings, it) to u16le(mappings, it + 2) },
    )
}

/** The LTE combo records of RES field 7 (res_twca_routes.py rrc_records). */
fun rrcRecords(raw: ByteArray): List<ByteKey> {
    val nested = protobufFields(field(protobufFields(raw), 7).valueBytes)
    return lteRecords(field(nested, 3).valueBytes, field(nested, 7).valueVarint)
}

/**
 * What a route descriptor presents, and what a combo component must present to use it (res_twca_routes.py
 * descriptor_signature / component_signature; layout in the port's docs/findings.md §3): band, UL presence, the
 * MIMO byte (0x12 = 2Rx, 0x22 = 4Rx), UL and DL bandwidth in 100 kHz units.
 */
data class RouteSignature(
    val band: Int,
    val hasUl: Boolean,
    val mimo: Int,
    val ulBandwidth: Int,
    val dlBandwidth: Int,
) : Comparable<RouteSignature> {
    // Python sorts the signature tuples; any total order gives the same multisets.
    override fun compareTo(other: RouteSignature): Int = compareValuesBy(
        this, other, { it.band }, { it.hasUl }, { it.mimo }, { it.ulBandwidth }, { it.dlBandwidth },
    )

    override fun toString(): String = "$band/${if (hasUl) "True" else "False"}/$mimo/$ulBandwidth/$dlBandwidth"
}

/**
 * res_twca_routes.py descriptor_signature: uint16 at 0 is band*4+2 (has UL) or band*4 (DL-only), byte 2 is MIMO,
 * uint16 at 6 is UL bandwidth and uint16 at 8 DL bandwidth. A 10-byte descriptor gives the same fields from its own
 * places ([RfDescriptor]).
 */
fun descriptorSignature(descriptor: ByteArray): RouteSignature {
    val code = RfDescriptor.code(descriptor)
    if (code % 4 != 0 && code % 4 != 2 || (RfDescriptor.isKi(descriptor) && code shr 11 != 0)) {
        throw IllegalArgumentException("unsupported descriptor direction code: 0x%04x".format(code))
    }
    return RouteSignature(
        RfDescriptor.band(descriptor), RfDescriptor.hasUl(descriptor), RfDescriptor.mimo(descriptor),
        RfDescriptor.ulBandwidth(descriptor), RfDescriptor.dlBandwidth(descriptor),
    )
}

/**
 * (DL class, DL antennas) → MIMO byte (res_twca_routes.py MIMO). Class A, C, D and E: one, two, three or four
 * contiguous carriers, every one at 2 or 4 layers (antenna enum "2", "2_2", "2_2_2", "2_2_2_2" and their "4" twins).
 * The donors route class D and E on descriptors of 60 and 80 MHz, and every such record of the OnePlus 13's cards
 * matches one row. Class B (two carriers apart in one band) is left out: the donors route it sometimes as class C,
 * sometimes as two class A carriers, and often neither.
 */
private val MIMO = mapOf(
    (1 to 2) to 0x12, (1 to 3) to 0x22, (3 to 6) to 0x12, (3 to 8) to 0x22,
    (4 to 12) to 0x12, (4 to 15) to 0x22, (5 to 20) to 0x12, (5 to 24) to 0x22,
)

/** A combo component's class is outside res_target_summary.py CC (Python raises KeyError there). */
class UnsupportedClassException(message: String) : IllegalArgumentException(message)

/** A combo component's (DL class, DL antennas) is outside res_twca_routes.py MIMO. */
class UnsupportedMimoException(message: String) : IllegalArgumentException(message)

/** res_twca_routes.py component_signature: bandwidth = `CC[chr(64 + class)] * 200` (100 kHz units). */
fun componentSignature(component: RrcComponent): RouteSignature {
    val mimo = MIMO[component.dlClass to component.dlAnt]
        ?: throw UnsupportedMimoException("unsupported DL class/MIMO: ${component.dlClass}/${component.dlAnt}")
    fun bandwidth(cls: Int): Int =
        (CC[classLetter(cls)] ?: throw UnsupportedClassException("unsupported bandwidth class $cls")) * 200
    val ul = if (component.ulClass != 0) bandwidth(component.ulClass) else 0
    return RouteSignature(component.band, component.ulClass > 0, mimo, ul, bandwidth(component.dlClass))
}

/**
 * A card's route matching state (res_twca_routes.py route_index): descriptors, mappings, route rows, and an index
 * from (table field, sorted signatures of each route ID's first descriptor) to the rows carrying it.
 */
class RouteIndex(
    val descriptors: List<ByteKey>,
    val mappings: List<Pair<Int, Int>>,
    val rows: LinkedHashMap<Int, List<List<Int>>>,
    val index: Map<Pair<Int, List<RouteSignature>>, List<Int>>,
) {
    /**
     * (table, sorted loose signatures) → the rows with them, in row order, each with the bands of its components that
     * take the UL path ([ulCaRows]); built on first use.
     */
    val looseIndex: Map<Pair<Int, List<RouteSignature>>, List<Pair<Int, List<Int>>>> by lazy {
        val out = HashMap<Pair<Int, List<RouteSignature>>, MutableList<Pair<Int, List<Int>>>>()
        for ((number, table) in rows) {
            for ((rowIndex, row) in table.withIndex()) {
                val firsts = row.dropLast(1).map { descriptors[mappings[it].first].bytes }
                val code2 = firsts.filter(RfDescriptor::hasUl).map(RfDescriptor::band)
                out.getOrPut(number to firsts.map(::looseSignature).sorted()) { mutableListOf() }.add(rowIndex to code2)
            }
        }
        out
    }
}

fun routeIndex(raw: ByteArray): RouteIndex {
    val tables = routeNodeTables(raw)
    val rows = routeFields(raw)
    val index = HashMap<Pair<Int, List<RouteSignature>>, MutableList<Int>>()
    for ((number, table) in rows) {
        for ((rowIndex, row) in table.withIndex()) {
            val signature = row.dropLast(1)
                .map { descriptorSignature(tables.descriptors[tables.mappings[it].first].bytes) }
                .sorted()
            index.getOrPut(number to signature) { mutableListOf() }.add(rowIndex)
        }
    }
    return RouteIndex(tables.descriptors, tables.mappings, rows, index)
}

/**
 * A route row by what it routes (res_twca_routes.py canonical_row): the (descriptor A, descriptor B) bytes of
 * each route ID but the terminator, then the terminator. Equal canonical rows are the same route.
 */
data class CanonicalRow(val pairs: List<Pair<ByteKey, ByteKey>>, val terminator: Int)

fun canonicalRow(row: List<Int>, descriptors: List<ByteKey>, mappings: List<Pair<Int, Int>>): CanonicalRow =
    CanonicalRow(
        row.dropLast(1).map { routeId -> mappings[routeId].let { (a, b) -> descriptors[a] to descriptors[b] } },
        row.last(),
    )

/** How one target sub-variant matched in the donor (res_twca_routes.py match_targets's statuses). */
enum class MatchStatus(val label: String) {
    UNIQUE("unique"),
    NO_MATCH("no_match"),
    MULTIPLE("multiple"),
    UNSUPPORTED_MIMO("unsupported_mimo"),

    /** Python raises KeyError (and stops) on a class outside CC; reported here instead. */
    UNSUPPORTED_CLASS("unsupported_class"),

    /** A UL CA record taken with one donor row per UL band on the UL path ([ulCaRows]); one match per row. */
    UL_CA("ul_ca"),

    /** A UL CA record whose donor rows are not the clean one-per-UL-band set ([ulCaRows] returned null). */
    UL_CA_UNCLEAR("ul_ca_unclear"),

    /**
     * A record with several rows that differ only in byte 11 of their descriptors ([txVariantRows]), taken with all of
     * them as the donor has them; one match per row.
     */
    TX_VARIANTS("tx_variants"),
}

/**
 * The [hits] of one record when they differ only in byte 11 of their 12-byte descriptors, component by component
 * (res_twca_routes.py tx_variant_rows), else null. The donor keeps such rows side by side (01 and 02 there; on the
 * OnePlus 13's cards 8A, 7A, 48A and some B66 combos), and the record names none of them, so all of them go in.
 */
fun txVariantRows(number: Int, hits: List<Int>, route: RouteIndex): List<Int>? {
    if (hits.size < 2) return null
    fun key(row: Int): List<ByteKey>? = route.rows.getValue(number)[row].dropLast(1).map { id ->
        val d = route.descriptors[route.mappings[id].first].bytes
        if (d.size != 12) return null
        ByteKey(d.copyOf().also { it[11] = 0 })
    }
    val first = key(hits[0]) ?: return null
    return if (hits.all { key(it) == first }) hits else null
}

/** One donor RRC record of a target combo and its route match (res_twca_routes.py match_targets's dicts). */
class TargetMatch(
    val target: String,
    val record: ByteKey,
    val recordIndex: Int,
    val expression: String,
    /** The route table field the component count selects ([TABLE_FOR_COMPONENTS]). */
    val field: Int,
    val signature: List<RouteSignature>,
    val status: MatchStatus,
    val hits: List<Int>,
    /** The matching row when [status] is [MatchStatus.UNIQUE], or this match's row when it is [MatchStatus.UL_CA] or [MatchStatus.TX_VARIANTS]. */
    val donorRow: Int?,
)

/** How many components of an RRC record carry UL (res_twca_routes.py ul_components). */
fun ulComponents(record: ByteArray): Int = components(record).count { it.ulClass > 0 }

/**
 * [descriptorSignature] with UL presence read from the UL bandwidth instead of the direction code
 * (res_twca_routes.py loose_signature). In a UL CA route row only one component has direction code 2; the others
 * keep code 0 but carry a UL bandwidth.
 */
fun looseSignature(descriptor: ByteArray): RouteSignature {
    val ul = RfDescriptor.ulBandwidth(descriptor)
    return RouteSignature(RfDescriptor.band(descriptor), ul > 0, RfDescriptor.mimo(descriptor), ul, RfDescriptor.dlBandwidth(descriptor))
}

/**
 * The donor rows of a UL CA record (UL on two or more components), or null when they are not clean
 * (res_twca_routes.py ul_ca_rows). The donor keeps one row per component that takes the UL path (direction code 2):
 * for UL on B28 and B7, one row with code 2 on B28 and one with code 2 on B7, both with UL bandwidth on both.
 * Accepted only when every row matching the record's signature (UL read from the bandwidth) has exactly one code-2
 * component, on a UL band, and the rows cover each UL band exactly once. Rows come back ordered by that band.
 */
fun ulCaRows(record: ByteArray, number: Int, signature: List<RouteSignature>, route: RouteIndex): List<Int>? {
    val ulBands = components(record).filter { it.ulClass > 0 }.map { it.band }.sorted()
    if (ulBands.toSet().size != ulBands.size) return null
    val hits = mutableListOf<Pair<Int, Int>>()
    for ((rowIndex, code2) in route.looseIndex[number to signature].orEmpty()) {
        if (code2.size != 1 || code2[0] !in ulBands) return null
        hits.add(code2[0] to rowIndex)
    }
    if (hits.map { it.first }.sorted() != ulBands) return null
    return hits.sortedWith(compareBy({ it.first }, { it.second })).map { it.second }
}

/**
 * Every RRC record of [raw] whose combo key is in [targets], matched against the card's own route rows
 * (res_twca_routes.py match_targets): the sorted component signatures must equal the signatures of exactly one
 * row in the table for that component count. Band, UL presence, DL MIMO and UL/DL bandwidth only; no RRC or row
 * order.
 */
fun matchTargets(
    raw: ByteArray,
    targets: Collection<String>,
    route: RouteIndex = routeIndex(raw),
    ulCa: Boolean = false,
    txVariants: Boolean = false,
): List<TargetMatch> {
    val wanted = targets.toSet()
    val matches = mutableListOf<TargetMatch>()
    for ((recordIndex, record) in rrcRecords(raw).withIndex()) {
        val expression = lteExpression(record.bytes)
        val target = simpleLte(expression)
        if (target !in wanted) continue
        val parts = components(record.bytes)
        val number = TABLE_FOR_COMPONENTS[parts.size]
            ?: throw IllegalArgumentException("no route table for ${parts.size} components") // Python: KeyError
        var signature: List<RouteSignature> = emptyList()
        val failed: MatchStatus? = try {
            signature = parts.map(::componentSignature).sorted()
            null
        } catch (_: UnsupportedMimoException) {
            MatchStatus.UNSUPPORTED_MIMO
        } catch (_: UnsupportedClassException) {
            MatchStatus.UNSUPPORTED_CLASS
        }
        val hits = if (failed == null) route.index[number to signature].orEmpty() else emptyList()
        var status = failed ?: when (hits.size) {
            0 -> MatchStatus.NO_MATCH
            1 -> MatchStatus.UNIQUE
            else -> MatchStatus.MULTIPLE
        }
        // res_twca_routes.py --ul-ca: a UL CA record has no row with its exact signature; take the donor's rows.
        if (ulCa && status == MatchStatus.NO_MATCH && ulComponents(record.bytes) >= 2) {
            val ulHits = ulCaRows(record.bytes, number, signature, route)
            if (ulHits == null) {
                status = MatchStatus.UL_CA_UNCLEAR
            } else {
                ulHits.forEach { hit ->
                    matches.add(TargetMatch(target, record, recordIndex, expression, number, signature, MatchStatus.UL_CA, ulHits, hit))
                }
                continue
            }
        }
        // res_twca_routes.py, --targets all: rows that differ only in byte 11 go in together.
        if (txVariants && status == MatchStatus.MULTIPLE) {
            val rows = txVariantRows(number, hits, route)
            if (rows != null) {
                rows.forEach { hit ->
                    matches.add(TargetMatch(target, record, recordIndex, expression, number, signature, MatchStatus.TX_VARIANTS, rows, hit))
                }
                continue
            }
        }
        matches.add(TargetMatch(target, record, recordIndex, expression, number, signature, status, hits, hits.singleOrNull()))
    }
    return matches
}

/**
 * The modem's sort key of a route row (res_twca_routes.py row_band_key): the band of each component, in row order.
 * Every stock card keeps each route table in this order, and the modem finds a row with a lower-bound binary search
 * over it (rfc_ca_bg_entries_binary_search), so a row out of order is never found.
 */
fun rowBandKey(row: List<Int>, descriptors: List<ByteKey>, mappings: List<Pair<Int, Int>>): List<Int> =
    row.dropLast(1).map { routeId -> RfDescriptor.band(descriptors[mappings[routeId].first].bytes) }

/** Python's tuple order on band keys. */
internal fun compareBandKeys(a: List<Int>, b: List<Int>): Int {
    for (i in 0 until minOf(a.size, b.size)) {
        if (a[i] != b[i]) return a[i].compareTo(b[i])
    }
    return a.size.compareTo(b.size)
}

/** The modem's search: lower bound with mid = (lo + hi) / 2 (res_twca_routes.py lower_bound). */
internal fun lowerBound(keys: List<List<Int>>, key: List<Int>): Int {
    var lo = 0
    var hi = keys.size
    while (lo < hi) {
        val mid = (lo + hi) / 2
        if (compareBandKeys(keys[mid], key) < 0) lo = mid + 1 else hi = mid
    }
    return lo
}

internal fun upperBound(keys: List<List<Int>>, key: List<Int>): Int {
    var lo = 0
    var hi = keys.size
    while (lo < hi) {
        val mid = (lo + hi) / 2
        if (compareBandKeys(keys[mid], key) <= 0) lo = mid + 1 else hi = mid
    }
    return lo
}

/** Rows whose key sorts before the previous row's (res_twca_routes.py band_order_inversions). */
fun bandOrderInversions(table: List<List<Int>>, descriptors: List<ByteKey>, mappings: List<Pair<Int, Int>>): List<Int> {
    val keys = table.map { rowBandKey(it, descriptors, mappings) }
    return (1 until keys.size).filter { compareBandKeys(keys[it], keys[it - 1]) < 0 }
}

/** Whether the modem's lower-bound search lands in the run of equal keys that holds [rowIndex]. */
fun reachable(table: List<List<Int>>, rowIndex: Int, descriptors: List<ByteKey>, mappings: List<Pair<Int, Int>>): Boolean {
    val keys = table.map { rowBandKey(it, descriptors, mappings) }
    var position = lowerBound(keys, keys[rowIndex])
    while (position < keys.size && compareBandKeys(keys[position], keys[rowIndex]) == 0) {
        if (position == rowIndex) return true
        position++
    }
    return false
}
