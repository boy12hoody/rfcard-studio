package im.hiroki.rfcardstudio.rfcard

/**
 * Adds EN-DC combos to an RF card's RES, each route translated from a donor card. Ported from qcom-rfcard-efs-override
 * (GPL-3.0) tools/res_endc.py add_endc; the output is byte for byte the same.
 *
 * RES field 5 keeps the EN-DC route tables next to the LTE ones in the same format: field 100 / 102 / 104 / 106 for
 * 2 / 3 / 4 / 5 band components, LTE components first (NR-CA: 68–76). A descriptor's byte 2 has the RX layers in its
 * high nibble and the technology in its low nibble (2 = LTE, 7 = NR); a mapping's second index picks the resource
 * from 5.31 for an LTE component and from 5.61 for an NR one; a contiguous NR component (descriptor byte 4 bit 0x10, DL
 * class C or D) indexes 5.65 / 5.66 instead, lists of two / three 5.61 indexes, one per carrier, each carrier holding
 * receivers and an RX PLL of its own (0542 n78C: devices 8–11 on PLL 2 and 4–7 on PLL 1, both on paths 136–139).
 * The RRC side is field 7: 7.1 NR band groups, 7.5 EN-DC references and 7.9 their count, 7.14 / 7.15 the band group
 * index tuples per component count and 7.16 the combo properties. A record matches its route row on (technology,
 * band, UL bandwidth, RX layers, DL bandwidth) per component.
 *
 * The first and last two of the 18 resource values are the same on both cards for the rows they share (0542 and
 * 0552: 48 EN-DC rows), so a donor resource is translated by replacing its sig_paths (votes from shared rows, EN-DC
 * first) and keeping the rest; it must then use receive and transmit path sets the base card's own rows use, as many
 * receive paths as the descriptor has layers. Rows are checked against the base's cmn (no shared receive chain or LNA
 * input between bands, no antenna switch port set two ways where the stock rows never do), against the RX PLLs the
 * resources hold (no two bands on one, [resourceReceivers]; no stock row does) and its stock pairs (mid/high-band
 * pairs, LTE or NR: n1, n3, n7 ride B1, B3, B7's front end); n77 / n78 / n79 have their own receive chains. Two
 * carriers of one band hold the same receivers and PLL or none in common, and the carriers of a contiguous component
 * none in common, as in every stock row of 137 cards ([receiverRelation]). With
 * lowering, an LTE mid/high-band component may take one of the base's own 2RX resources (B7 on 0542). A translated
 * resource keeps the donor's PLLs; when they clash and lowering does not help, each component may take any of the
 * base's own resources of its band and shape instead (Translator.reassign).
 * New rows go where they sort: by the number of NR components, then the band of each component.
 */
object RfCardEndc {

    val ENDC_TABLE_FOR_COMPONENTS: Map<Int, Int> = mapOf(2 to 100, 3 to 102, 4 to 104, 5 to 106)
    internal val ENDC_FIELDS = listOf(100, 102, 104, 106)
    internal val LTE_FIELDS = listOf(36, 38, 40, 42, 44)

    /**
     * The RRC fields of one combo kind (references, their count, band group index tuples, segment offsets, properties):
     * EN-DC 7.5 / 7.9 / 7.14 / 7.15 / 7.16, NR-CA 7.4 / 7.8 / 7.11 / 7.12 / 7.13, both on the 7.1 band groups.
     */
    internal val ENDC_RRC = listOf(5, 9, 14, 15, 16)
    internal val NRCA_RRC = listOf(4, 8, 11, 12, 13)
    internal val NRCA_FIELDS = listOf(68, 70, 72, 74, 76)
    private val COMPONENTS: Map<Int, Int> = linkedMapOf(
        36 to 1, 38 to 2, 40 to 3, 42 to 4, 44 to 5, 68 to 1, 70 to 2, 72 to 3, 74 to 4, 76 to 5,
        100 to 2, 102 to 3, 104 to 4, 106 to 5,
    )

    /** res_endc.py DEFAULT_LTE_BANDS / DEFAULT_NR_BANDS: the bands of the three Taiwan networks. */
    val DEFAULT_LTE_BANDS: List<Int> = listOf(1, 3, 7, 8, 28, 38, 41)
    val DEFAULT_NR_BANDS: List<Int> = listOf(1, 3, 28, 78)
    private val SEPARATE_NR_BANDS = setOf(77, 78, 79)
    private val LOWER_ANTENNAS = mapOf(3 to 2, 8 to 6)

    /** Rows with more combinations than this are not reassigned (res_endc.py REASSIGN_LIMIT). */
    private const val REASSIGN_LIMIT = 200_000L

    /** Lists of ints in Python's tuple order. */
    private val LIST_ORDER = Comparator<List<Int>> { a, b ->
        for (i in 0 until minOf(a.size, b.size)) if (a[i] != b[i]) return@Comparator a[i].compareTo(b[i])
        a.size.compareTo(b.size)
    }
    /** Lists of resource lists (a contiguous component's carriers) in Python's tuple order. */
    private val ELEMENTS_ORDER = Comparator<List<List<Int>>> { a, b ->
        for (i in 0 until minOf(a.size, b.size)) {
            val c = LIST_ORDER.compare(a[i], b[i])
            if (c != 0) return@Comparator c
        }
        a.size.compareTo(b.size)
    }
    private const val ENDC_VOTE_WEIGHT = 1000
    const val LTE_TECH = 2
    const val NR_TECH = 7

    /** Bandwidth enum of the RFCard schema (MPSS.DE.9.0 NR5G_8RX), MHz per carrier. */
    private val BW_NAMES: List<String> = (
        "DEFAULT 5 10 15 20 20_20 20_20_20 20_20_20_20 20_20_20_20_20 25 30 40 50 50_50 50_50_50 50_50_50_50 " +
            "50_50_50_50_50 60 70 80 90 100 100_60 100_100 100_100_100 100_100_100_100 100_100_100_100_100 " +
            "100_100_100_100_100_100 100_100_100_100_100_100_100 100_100_100_100_100_100_100_100 40_40 60_40 100_40 " +
            "200 200_200 200_200_200 200_200_200_200 10_10 25_25 40_10 40_20 35 30_20 60_60 30_30 45 50_5 50_10 50_15 " +
            "50_20 40_15 15_15 30_25 20_10 20_15 5_5 80_80 80_20 40_30 100_90 30_10 100_20 80_40 50_40 100_50 100_80"
        ).split(" ")

    private val ANTENNA_NAMES: List<String> = buildList {
        addAll(listOf("INVALID", "1", "2", "4"))
        for (count in 2..8) {
            add(List(count) { "1" }.joinToString("_"))
            for (k in 1..count) add((List(k) { "2" } + List(count - k) { "1" }).joinToString("_"))
            for (k in 1..count) add((List(k) { "4" } + List(count - k) { "2" }).joinToString("_"))
        }
        addAll(listOf("8", "8_4", "8_4_4", "8_8", "6", "4_8", "6_4", "4_6", "6_6"))
    }

    /** A bandwidth enum → total bandwidth in 100 kHz; 0 for DEFAULT or unknown. */
    fun bandwidthTotal(index: Int): Int =
        if (index <= 0 || index >= BW_NAMES.size) 0 else BW_NAMES[index].split("_").sumOf { it.toInt() * 10 }

    fun maxLayers(index: Int): Int =
        if (index <= 0 || index >= ANTENNA_NAMES.size) 0 else ANTENNA_NAMES[index].split("_").maxOf { it.toInt() }

    /** NR band group bit fields: (32-bit word, shift, width), as res_endc.py BG_FIELDS. */
    private val BG_FIELDS: Map<String, Triple<Int, Int, Int>> = mapOf(
        "tech" to Triple(0, 0, 2), "band" to Triple(0, 2, 9), "dl_bw_class" to Triple(0, 11, 5),
        "dl_bw_per_cc" to Triple(0, 16, 7), "ul_bw_class" to Triple(0, 23, 5), "ul_bw_per_cc" to Triple(1, 0, 7),
        "dl_ant" to Triple(1, 7, 7), "ul_ant" to Triple(1, 14, 7), "max_scs" to Triple(1, 21, 3),
        "ul_qam_cap_index" to Triple(1, 24, 2), "num_tx_meeting_combo_pc" to Triple(2, 6, 2),
    )

    fun bgGet(bg: ByteKey, name: String): Int {
        val (word, shift, width) = BG_FIELDS.getValue(name)
        return ((u32le(bg.bytes, 4 * word) shr shift) and ((1L shl width) - 1)).toInt()
    }

    fun bgSet(bg: ByteKey, name: String, value: Int): ByteKey {
        val (word, shift, width) = BG_FIELDS.getValue(name)
        val out = bg.bytes.copyOf()
        val mask = ((1L shl width) - 1) shl shift
        val current = u32le(out, 4 * word)
        putU32le(out, 4 * word, (current and mask.inv() and 0xFFFFFFFFL) or ((value.toLong() shl shift) and mask))
        return ByteKey(out)
    }

    private fun packedVarints(data: ByteArray): List<Int> {
        val values = ArrayList<Int>()
        var pos = 0
        while (pos < data.size) {
            val (value, next) = readVarint(data, pos)
            values.add(value.toInt())
            pos = next
        }
        return values
    }

    internal fun rxPaths(values: List<Int>): List<Int> = RX_SLOTS.filter { slotUsed(values, it) }.map { slotPath(values, it) }
    private fun txPaths(values: List<Int>): List<Int> = TX_SLOTS.filter { slotUsed(values, it) }.map { slotPath(values, it) }

    private fun compareBytes(a: ByteKey, b: ByteKey): Int {
        val x = a.bytes
        val y = b.bytes
        for (i in 0 until minOf(x.size, y.size)) {
            val c = (x[i].toInt() and 0xFF) - (y[i].toInt() and 0xFF)
            if (c != 0) return c
        }
        return x.size - y.size
    }

    private val BYTES_ORDER = Comparator<ByteKey> { a, b -> compareBytes(a, b) }

    internal fun compareInts(a: List<Int>, b: List<Int>): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val c = a[i].compareTo(b[i])
            if (c != 0) return c
        }
        return a.size - b.size
    }

    private val INTS_ORDER = Comparator<List<Int>> { a, b -> compareInts(a, b) }

    private fun topPath(counter: Map<Int, Int>): Int =
        counter.entries.minWithOrNull(compareBy<Map.Entry<Int, Int>>({ -it.value }, { it.key }))!!.key

    private fun pairKey(p: Int, q: Int): Long =
        if (p <= q) (p.toLong() shl 32) or q.toLong() else (q.toLong() shl 32) or p.toLong()

    private fun tagOf(tech: Int, band: Int) = "${if (tech == LTE_TECH) "B" else "n"}$band"

    /**
     * How two carriers of one band sit on the receivers (res_endc.py receiver_relation): "same" (the same devices and
     * PLL), "apart" (none in common) or null (some in common, which no stock row does).
     */
    internal fun receiverRelation(va: List<Int>, vc: List<Int>): String? {
        val ra = resourceReceivers(va)
        val rc = resourceReceivers(vc)
        return when {
            ra == rc -> "same"
            ra.none { it in rc } -> "apart"
            else -> null
        }
    }

    /**
     * Null when an NR band group's DL class is built (A; C through 5.65; D through 5.66, which SM8975 cards do not
     * keep), else why not (res_endc.py nr_class_reason).
     */
    internal fun nrClassReason(bg: ByteKey, ki: Boolean): String? {
        val cls = bgGet(bg, "dl_bw_class")
        if (cls == 1 || cls == 3 || (cls == 4 && !ki)) return null
        return "NR DL class ${if (cls != 0) (64 + cls).toChar() else '_'} is not built"
    }

    /** One component of a route row. */
    class Comp(
        val tech: Int,
        val band: Int,
        val ul: Boolean,
        val descriptor: ByteKey,
        val resources: List<List<Int>>,
        val contiguous: Boolean,
    )

    /** The route side of a RES (res_endc.py Card). */
    class Card(raw: ByteArray) {
        val field5: ByteArray
        val top6: ByteArray
        val descriptors: List<ByteKey>
        val mappings: List<Pair<Int, Int>>
        val r31: List<List<Int>>
        val r61: List<List<Int>>
        internal val r65: List<List<Int>>
        internal val r66: List<List<Int>>
        val rows = LinkedHashMap<Int, List<List<Int>>>()

        init {
            val top = protobufFields(raw)
            field5 = field(top, 5).valueBytes
            top6 = field(top, 6).valueBytes
            val f5 = protobufFields(field5)
            val t6 = protobufFields(top6)
            val d = field(t6, 1).valueBytes
            val m = field(t6, 3).valueBytes
            descriptors = splitDescriptors(d, descriptorSize(d.size, field(t6, 2).valueVarint))
            mappings = (0 until m.size / MAPPING_SIZE).map { u16le(m, it * 4) to u16le(m, it * 4 + 2) }
            r31 = f5.filter { it.number == 31 }.map { resourceValues(it.valueBytes) }
            r61 = f5.filter { it.number == 61 }.map { resourceValues(it.valueBytes) }
            if (field(f5, 32).valueVarint != r31.size.toLong() || (r61.isNotEmpty() && field(f5, 62).valueVarint != r61.size.toLong())) {
                throw IllegalArgumentException("field 5.32 / 5.62 does not count 5.31 / 5.61")
            }
            r65 = f5.filter { it.number == 65 }.map { packedVarints(field(protobufFields(it.valueBytes), 1).valueBytes) }
            r66 = f5.filter { it.number == 66 }.map { packedVarints(field(protobufFields(it.valueBytes), 1).valueBytes) }
            for ((number, count) in COMPONENTS) {
                val entry = f5.firstOrNull { it.number == number } ?: continue
                val payload = entry.valueBytes
                val width = 2 * (count + 1)
                if (payload.size % width != 0) throw IllegalArgumentException("route field $number is not a multiple of $width")
                rows[number] = (0 until payload.size / width).map { r -> (0..count).map { u16le(payload, r * width + 2 * it) } }
            }
        }

        fun component(routeId: Int): Comp {
            val (a, b) = mappings[routeId]
            val d = descriptors[a]
            val tech = RfDescriptor.tech(d.bytes)
            val contiguous = RfDescriptor.contiguousNr(d.bytes)
            val resources = if (contiguous) {
                // SM8975 cards keep no 5.66; which list a class D descriptor indexes there is not known, and these
                // rows are never built, so its resources are left out of the votes.
                val lists = when (RfDescriptor.dlClass(d.bytes)) {
                    3 -> r65
                    4 -> if (RfDescriptor.isKi(d.bytes)) null else r66
                    else -> null
                }
                if (lists != null && b < lists.size) lists[b].map { r61[it] } else emptyList()
            } else {
                listOf((if (tech == NR_TECH) r61 else r31)[b])
            }
            return Comp(tech, RfDescriptor.band(d.bytes), RfDescriptor.hasUl(d.bytes), d, resources, contiguous)
        }

        fun components(row: List<Int>): List<Comp> = row.dropLast(1).map(::component)
    }

    internal fun descriptorSignature(d: ByteKey): List<Int> {
        val x = d.bytes
        return listOf(
            RfDescriptor.tech(x), RfDescriptor.band(x), if (RfDescriptor.hasUl(x)) RfDescriptor.ulBandwidth(x) else 0,
            RfDescriptor.rxLayers(x), RfDescriptor.dlBandwidth(x),
        )
    }

    internal fun bgSignature(bg: ByteKey): List<Int> {
        val tech = when (bgGet(bg, "tech")) {
            1 -> LTE_TECH
            2 -> NR_TECH
            else -> -1
        }
        val ul = if (bgGet(bg, "ul_bw_class") != 0) bandwidthTotal(bgGet(bg, "ul_bw_per_cc")) else 0
        return listOf(tech, bgGet(bg, "band"), ul, maxLayers(bgGet(bg, "dl_ant")), bandwidthTotal(bgGet(bg, "dl_bw_per_cc")))
    }

    private fun sortedSignature(signatures: List<List<Int>>): List<List<Int>> = signatures.sortedWith(INTS_ORDER)

    /** The sort key of an EN-DC route row: the number of NR components, then the band of each in row order. */
    internal fun rowKey(row: List<Int>, descriptors: List<ByteKey>, mappings: List<Pair<Int, Int>>): List<Int> {
        val ds = row.dropLast(1).map { descriptors[mappings[it].first] }
        return listOf(ds.count { RfDescriptor.tech(it.bytes) == NR_TECH }) + ds.map { RfDescriptor.band(it.bytes) }
    }

    internal fun lowerBound(keys: List<List<Int>>, key: List<Int>): Int {
        var lo = 0
        var hi = keys.size
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (compareInts(keys[mid], key) < 0) lo = mid + 1 else hi = mid
        }
        return lo
    }

    internal fun upperBound(keys: List<List<Int>>, key: List<Int>): Int {
        var lo = 0
        var hi = keys.size
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (compareInts(keys[mid], key) <= 0) lo = mid + 1 else hi = mid
        }
        return lo
    }

    internal fun inOrder(keys: List<List<Int>>): Boolean = (1 until keys.size).none { compareInts(keys[it], keys[it - 1]) < 0 }

    /** The EN-DC (with [NRCA_RRC], the NR-CA) part of RES field 7 (res_endc.py Rrc). */
    internal class Rrc(val raw: ByteArray, private val numbers: List<Int> = ENDC_RRC) {
        val bgs: ByteArray
        val refs: List<Pair<Int, Int>>
        val index: List<Int>
        val offsets: List<Int>
        val props: List<ByteKey>
        val segments: Map<Int, List<List<Int>>>

        init {
            val f = protobufFields(raw)
            val (fRefs, fCount, fIndex, fOffsets, fProps) = numbers
            bgs = field(f, 1).valueBytes
            val r = field(f, fRefs).valueBytes
            val count = field(f, fCount).valueVarint.toInt()
            refs = (0 until r.size / 4).map { u16le(r, it * 4) to u16le(r, it * 4 + 2) }.take(count)
            if (refs.size != count || r.size != 4 * count) throw IllegalArgumentException("RRC field 7.$fRefs does not hold 7.$fCount references")
            val ix = field(f, fIndex).valueBytes
            index = (0 until ix.size / 2).map { u16le(ix, it * 2) }
            offsets = packedVarints(field(f, fOffsets).valueBytes)
            val p = field(f, fProps).valueBytes
            props = (0 until p.size / 12).map { ByteKey(p.copyOfRange(it * 12, it * 12 + 12)) }
            segments = readSegments()
        }

        val bgCount: Int get() = bgs.size / 12

        fun bg(i: Int): ByteKey = ByteKey(bgs.copyOfRange(12 * i, 12 * i + 12))

        private fun readSegments(): Map<Int, List<List<Int>>> {
            val sizes = HashMap<Int, Int>()
            for ((bi, pi) in refs) {
                val n = numBands(props[pi])
                sizes[n] = maxOf(sizes[n] ?: 0, bi + 1)
            }
            val segments = LinkedHashMap<Int, List<List<Int>>>()
            for (n in sizes.keys.sorted()) {
                val start = offsets[n - 1]
                segments[n] = (0 until sizes.getValue(n)).map { k -> index.subList(start + n * k, start + n * k + n).toList() }
            }
            val (rebuilt, rebuiltOffsets) = encodeSegments(segments)
            if (rebuilt != index || rebuiltOffsets != offsets) throw IllegalArgumentException("RRC field 7.${numbers[2]} / 7.${numbers[3]} layout not understood")
            return segments
        }

        fun encodeSegments(segments: Map<Int, List<List<Int>>>): Pair<List<Int>, List<Int>> {
            val out = ArrayList<Int>()
            val offs = MutableList(offsets.size) { 0 }
            for (n in 1..offsets.size) {
                val segment = segments[n]
                if (!segment.isNullOrEmpty()) {
                    offs[n - 1] = out.size
                    segment.forEach { out.addAll(it) }
                }
            }
            return out to offs
        }

        fun record(k: Int): Pair<List<ByteKey>, ByteKey> {
            val (bi, pi) = refs[k]
            val prop = props[pi]
            return segments.getValue(numBands(prop))[bi].map(::bg) to prop
        }

        companion object {
            fun numBands(prop: ByteKey): Int {
                val b = prop.bytes
                val bits = (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8) or ((b[2].toInt() and 0xFF) shl 16)
                return (bits shr 16) and 0x3F
            }
        }
    }

    private fun bgPart(bg: ByteKey): String {
        val cls = bgGet(bg, "dl_bw_class")
        return "${if (bgGet(bg, "tech") == 2) "n" else ""}${bgGet(bg, "band")}${if (cls != 0) (64 + cls).toChar() else '_'}"
    }

    /** The name of every EN-DC record of a decompressed res, in order ([recordName]). */
    fun recordNames(raw: ByteArray): List<String> =
        Rrc(field(protobufFields(raw), 7).valueBytes).let { rrc -> rrc.refs.indices.map { recordName(rrc.record(it).first) } }

    /** "28A-3A+n78A": LTE then NR components, each by band (highest first) and class. */
    fun recordName(bgs: List<ByteKey>): String {
        val lte = bgs.filter { bgGet(it, "tech") == 1 }.sortedBy { -bgGet(it, "band") }
        val nr = bgs.filter { bgGet(it, "tech") == 2 }.sortedBy { -bgGet(it, "band") }
        return lte.joinToString("-") { bgPart(it) } + "+" + nr.joinToString("-") { bgPart(it) }
    }

    fun recordExpression(bgs: List<ByteKey>): String = bgs.joinToString("+") { bg ->
        val cls = bgGet(bg, "dl_bw_class")
        "${if (bgGet(bg, "tech") == 1) "B" else "N"}${bgGet(bg, "band")}${if (cls != 0) (64 + cls).toChar() else '_'}" +
            "x${maxLayers(bgGet(bg, "dl_ant"))}" + if (bgGet(bg, "ul_bw_class") != 0) "u" else ""
    }

    internal class CmnPath(
        val receive: Int?, val lna: Set<Pair<Int, Int>>, val switches: Map<Pair<Int, Int>, Int>,
        /** The envelope tracker outputs on a transmit path's chain: one per transmit device ([Translator.trackers]). */
        val trackers: Set<Pair<Int, Int>>,
    )

    /** sig_path → receive chain byte, LNA inputs and antenna switch states, from a card's cmn (res_endc.py cmn_paths). */
    internal fun cmnPaths(cmnRaw: ByteArray): Map<Int, CmnPath> {
        val out = HashMap<Int, CmnPath>()
        for ((path, chain) in cmnPathChains(cmnRaw)) {
            var receive: Int? = null
            val lna = HashSet<Pair<Int, Int>>()
            val switches = LinkedHashMap<Pair<Int, Int>, Int>()
            val trackers = HashSet<Pair<Int, Int>>()
            for (element in protobufFields(chain)) {
                if (element.number != 2) continue
                val values = HashMap<Int, Int>()
                var setting = ByteArray(0)
                for (item in protobufFields(element.valueBytes)) {
                    if (item.wire == 0) values[item.number] = item.valueVarint.toInt()
                    else if (item.number == 4) setting = item.bytes ?: ByteArray(0)
                }
                val kind = values[1] ?: 0
                val device = values[2] ?: 0
                val port = values[3] ?: 0
                if (kind == 0 && device == 48 && setting.isNotEmpty() && receive == null) {
                    receive = setting[0].toInt() and 0xFF
                } else if (kind == 13) {
                    lna.add(device to port)
                } else if (kind == 1 && setting.isNotEmpty()) {
                    switches[device to port] = setting[0].toInt() and 0xFF
                } else if (kind == 2) {
                    trackers.add(device to port)
                }
            }
            out[path] = CmnPath(receive, lna, switches, trackers)
        }
        return out
    }

    /**
     * Translators kept across [add] calls on one base card (as shipped) and one cmn, by donor card: a donor's routes
     * translate the same in its single build and in the merged one. Each one is used by one call at a time.
     */
    class Translators {
        internal val byDonor = java.util.concurrent.ConcurrentHashMap<String, Any>()

        /**
         * A donor's build is over: with [keep] its translator stays for the next build without what only the search
         * remembered ([Translator.release]), else it goes. On a phone the heap is 256 MB, and the translators of every
         * card of a firmware, each with all its search had asked, did not fit in it.
         */
        internal fun settle(donorCard: String, keep: Boolean) {
            if (keep) (byDonor[donorCard] as? Translator)?.release() else byDonor.remove(donorCard)
        }
    }

    /**
     * res_endc.py EndcTranslator: translates donor rows (EN-DC or NR-CA) to the base card's resources and checks them
     * against its cmn and stock rows. A component's resources are a list of 5.31 / 5.61 values: one, or one per
     * carrier of a contiguous NR component.
     */
    internal class Translator(val stock: Card, donor: Card, cmnRaw: ByteArray) {
        private val cmn = cmnPaths(cmnRaw)
        val votes = HashMap<Pair<Int, Int>, HashMap<Int, Int>>()
        val pairs = HashSet<Long>()
        val mixedSwitches = HashSet<Pair<Int, Int>>()

        /** Resource pairs that hold a PLL together on two bands of one base row ([resourceReceivers]); empty on every stock card. */
        val sharedReceivers = HashSet<Pair<List<Int>, List<Int>>>()

        /**
         * The receivers the base card's own resources name. A donor of another chip can name more: myron's n78 on the
         * fourth PLL (0xA9 / 0x66) made the OnePlus 13's modem crash when the network set it up (2026-12-17,
         * rfdevice_trx_path_alloc.cpp:3945 get_channel_based_rx_alloc).
         */
        private val receivers = (stock.r31 + stock.r61).flatMapTo(HashSet()) { resourceReceivers(it) }

        /** Transmit path sets of two UL components on one device that a stock row has all the same. */
        private val sharedTx = HashSet<Pair<Set<Int>, Set<Int>>>()

        private val pllSharing = PllSharing()

        private fun byBand(parts: List<Pair<Comp, List<List<Int>>>>) = parts.map { (comp, elements) -> (comp.tech to comp.band) to elements }

        /** The base's own resources by (technology, band, RX count, TX count), sorted as Python sorts tuples ([reassign]). */
        val own = HashMap<List<Int>, List<List<Int>>>()

        /** The base's own contiguous resource lists by (technology, band, DL class, TX count of the first carrier). */
        val ownContiguous = HashMap<List<Int>, List<List<List<Int>>>>()
        val rxSets = HashMap<Pair<Int, Int>, HashSet<Set<Int>>>()
        val txSets = HashMap<Pair<Int, Int>, HashSet<Set<Int>>>()
        val candidates = HashMap<List<Int>, List<Int>>()
        private val plans = HashMap<Pair<List<Int>, Boolean>, Triple<List<List<List<Int>>>?, List<Int>, String?>>()

        /** [plan] of a donor row (table, row index), kept: it depends on nothing but the two cards and the cmn. */
        fun planRow(row: List<Int>, comps: List<Comp>, lower: Boolean) = plans.getOrPut(row to lower) { plan(comps, lower) }

        init {
            for ((fields, weight) in listOf(ENDC_FIELDS to ENDC_VOTE_WEIGHT, LTE_FIELDS to 1, NRCA_FIELDS to 1)) {
                val donorRows = HashMap<List<ByteKey>, List<Comp>>()
                for (number in fields) {
                    for (row in donor.rows[number] ?: emptyList()) {
                        val comps = donor.components(row)
                        donorRows.putIfAbsent(comps.map { it.descriptor }.sortedWith(BYTES_ORDER), comps)
                    }
                }
                val seen = HashSet<List<ByteKey>>()
                for (number in fields) {
                    for (row in stock.rows[number] ?: emptyList()) {
                        val comps = stock.components(row)
                        val key = comps.map { it.descriptor }.sortedWith(BYTES_ORDER)
                        val other = donorRows[key]
                        if (key in seen || other == null) continue
                        seen.add(key)
                        val baseSorted = comps.sortedWith(compareBy(BYTES_ORDER) { it.descriptor })
                        val donorSorted = other.sortedWith(compareBy(BYTES_ORDER) { it.descriptor })
                        for ((b, d) in baseSorted.zip(donorSorted)) {
                            for ((bv, dv) in b.resources.zip(d.resources)) {
                                if (bv.subList(0, 2) != dv.subList(0, 2) || bv.subList(16, 18) != dv.subList(16, 18)) continue
                                for (k in PATH_SLOTS) {
                                    if (slotUsed(bv, k) && slotUsed(dv, k)) {
                                        val counter = votes.getOrPut(b.band to slotPath(dv, k)) { HashMap() }
                                        val path = slotPath(bv, k)
                                        counter[path] = (counter[path] ?: 0) + weight
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val endcUse = HashMap<List<Int>, HashSet<Int>>()
            val otherUse = HashMap<List<Int>, HashSet<Int>>()
            val ownSets = HashMap<List<Int>, HashSet<List<Int>>>()
            val ownContiguousSets = HashMap<List<Int>, HashSet<List<List<Int>>>>()
            for ((number, table) in stock.rows) {
                for (row in table) {
                    val comps = stock.components(row)
                    pllSharing.learn(byBand(comps.map { it to it.resources }))
                    for (c in comps) {
                        if (c.contiguous) {
                            if (c.resources.isNotEmpty()) {
                                val key = listOf(c.tech, c.band, RfDescriptor.dlClass(c.descriptor.bytes), txPaths(c.resources[0]).size)
                                ownContiguousSets.getOrPut(key) { HashSet() }.add(c.resources)
                            }
                        } else {
                            val values = c.resources[0]
                            ownSets.getOrPut(listOf(c.tech, c.band, rxPaths(values).size, txPaths(values).size)) { HashSet() }.add(values)
                        }
                        for (values in c.resources) {
                            rxSets.getOrPut(c.tech to c.band) { HashSet() }.add(rxPaths(values).toSet())
                            txSets.getOrPut(c.tech to c.band) { HashSet() }.add(txPaths(values).toSet())
                        }
                        if (c.tech == LTE_TECH) {
                            for (values in c.resources) {
                                val shape = resourceShape(values)
                                val key = listOf(c.band, shape.first, shape.second)
                                (if (number in ENDC_FIELDS) endcUse else otherUse).getOrPut(key) { HashSet() }.add(stock.r31.indexOf(values))
                                endcUse.getOrPut(key) { HashSet() }
                                otherUse.getOrPut(key) { HashSet() }
                            }
                        }
                    }
                    for (i in comps.indices) {
                        for (j in i + 1 until comps.size) {
                            val a = comps[i]
                            val c = comps[j]
                            if (a.tech == c.tech && a.band == c.band) continue
                            for (va in a.resources) {
                                for (vc in c.resources) {
                                    for (p in resourcePaths(va)) for (q in resourcePaths(vc)) pairs.add(pairKey(p, q))
                                    if (resourceReceivers(va).any { it in resourceReceivers(vc) }) {
                                        sharedReceivers.add(va to vc)
                                        sharedReceivers.add(vc to va)
                                    }
                                    if (trackers(va).any { it in trackers(vc) }) {
                                        sharedTx.add(txPaths(va).toSet() to txPaths(vc).toSet())
                                        sharedTx.add(txPaths(vc).toSet() to txPaths(va).toSet())
                                    }
                                    val sa = switches(rxPaths(va))
                                    val sc = switches(rxPaths(vc))
                                    for (k in sa.keys.intersect(sc.keys)) if (sa[k] != sc[k]) mixedSwitches.add(k)
                                }
                            }
                        }
                    }
                }
            }
            for (key in endcUse.keys) {
                val endc = endcUse.getValue(key)
                val other = otherUse.getValue(key)
                candidates[key] = endc.sorted() + (other - endc).sorted()
            }
            ownSets.forEach { (key, values) -> own[key] = values.sortedWith(LIST_ORDER) }
            ownContiguousSets.forEach { (key, values) -> ownContiguous[key] = values.sortedWith(ELEMENTS_ORDER) }
        }

        /**
         * The envelope tracker outputs behind a resource's transmit paths: one per transmit device. On 0542 output 0 is
         * rfm device 12 (B3's path 46, n78's 141) and output 1 device 13 (B3's 45, B7's 61, B8's 66), as traced on
         * 2026-12-17. B3 on 46 with n78 on 141 crashed the modem: rf_nr5g_scout_cfg.c:1287 slot already taken, rfm_dev 12.
         * Stock rows have two UL bands on one output only for a few pairs ([sharedTx]), and never on 0542.
         * A band transmits when its resource has a TX path, whatever its descriptor says: in an NR-CA or LTE row with
         * two uplinks only the first carries direction code 2. On the OnePlus 15's 0305 output 0 is n41's 316 and 882
         * and n79's 496, output 1 n41's 319 and n28's 106; its own rows put n41 on 319 next to n79 and on 316 next to
         * n28, and a translated n41 + n79 row with 882 and 496 went unseen while only code 2 counted (2026-12-18).
         */
        private fun trackers(values: List<Int>): Set<Pair<Int, Int>> = txPaths(values).flatMapTo(HashSet()) { cmn[it]?.trackers ?: emptySet() }

        fun switches(paths: List<Int>): Map<Pair<Int, Int>, Int> {
            val out = LinkedHashMap<Pair<Int, Int>, Int>()
            for (p in paths) cmn[p]?.let { out.putAll(it.switches) }
            return out
        }

        /** One donor resource with the base card's sig_paths, or null and why not. */
        private fun translateValues(comp: Comp, donorValues: List<Int>): Pair<List<Int>?, String?> {
            val values = donorValues.toMutableList()
            val tag = tagOf(comp.tech, comp.band)
            for (k in PATH_SLOTS) {
                if (!slotUsed(values, k)) continue
                val counter = votes[comp.band to slotPath(values, k)]
                if (counter.isNullOrEmpty()) return null to "$tag sig_path ${slotPath(values, k)} has no base counterpart"
                setSlotPath(values, k, topPath(counter))
            }
            val layers = RfDescriptor.rxLayers(comp.descriptor.bytes)
            val rx = rxPaths(values)
            if (rx.size != layers) return null to "$tag resource has ${rx.size} receive paths for $layers layers"
            if (rx.toSet() !in (rxSets[comp.tech to comp.band] ?: emptySet<Set<Int>>())) {
                return null to "$tag receive paths ${rx.joinToString(", ", "[", "]")} are not a set the base card uses"
            }
            val tx = txPaths(values).toSet()
            if (tx.isNotEmpty() && tx !in (txSets[comp.tech to comp.band] ?: emptySet<Set<Int>>())) {
                return null to "$tag transmit paths ${tx.sorted().joinToString(", ", "[", "]")} are not a set the base card uses"
            }
            return values to null
        }

        /** The donor component's resources (one per carrier) with the base card's sig_paths, or null and why not. */
        fun translate(comp: Comp): Pair<List<List<Int>>?, String?> {
            if (comp.resources.isEmpty()) return null to "${tagOf(comp.tech, comp.band)} contiguous carriers have no resource list"
            val out = ArrayList<List<Int>>()
            for (values in comp.resources) {
                val (translated, reason) = translateValues(comp, values)
                if (reason != null) return null to reason
                out.add(translated!!)
            }
            return out to null
        }

        /** Null when a carrier of one band and a carrier of another may share a row, else why not. */
        private fun checkPair(a: Comp, va: List<Int>, c: Comp, vc: List<Int>): String? {
            val label = "${tagOf(a.tech, a.band)}/${tagOf(c.tech, c.band)}"
            if (resourcePaths(va).toSet().intersect(resourcePaths(vc).toSet()).isNotEmpty()) return "$label repeat a sig_path"
            if (resourceReceivers(va).any { it in resourceReceivers(vc) } && (va to vc) !in sharedReceivers) {
                return "$label hold one receiver"
            }
            if (trackers(va).any { it in trackers(vc) } && (txPaths(va).toSet() to txPaths(vc).toSet()) !in sharedTx) {
                return "$label transmit on one device"
            }
            val ra = rxPaths(va)
            val rc = rxPaths(vc)
            val chainsA = ra.mapNotNull { cmn[it]?.receive }.toSet()
            val chainsC = rc.mapNotNull { cmn[it]?.receive }.toSet()
            if (chainsA.intersect(chainsC).isNotEmpty()) return "$label share a receive chain"
            val lnaA = ra.flatMap { cmn[it]?.lna ?: emptySet() }.toSet()
            val lnaC = rc.flatMap { cmn[it]?.lna ?: emptySet() }.toSet()
            if (lnaA.intersect(lnaC).isNotEmpty()) return "$label share an LNA input"
            val sa = switches(ra)
            val sc = switches(rc)
            if (sa.keys.intersect(sc.keys).any { sa[it] != sc[it] && it !in mixedSwitches }) return "$label set an antenna switch two ways"
            if (a.band in LOW_BANDS || c.band in LOW_BANDS) return null
            if ((a.tech == NR_TECH && a.band in SEPARATE_NR_BANDS) || (c.tech == NR_TECH && c.band in SEPARATE_NR_BANDS)) return null
            var unseen = 0
            for (p in resourcePaths(va)) for (q in resourcePaths(vc)) if (pairKey(p, q) !in pairs) unseen++
            if (unseen > 0) return "$label: $unseen sig_path pairs the base card never routes together"
            return null
        }

        /** Null when a component's resources are right by themselves, else why not. */
        private fun checkOne(comp: Comp, elements: List<List<Int>>): String? {
            if (elements.any { values -> resourceReceivers(values).any { it !in receivers } }) {
                return "${tagOf(comp.tech, comp.band)} holds a receiver the base card does not have"
            }
            for (i in elements.indices) for (j in i + 1 until elements.size) {
                if (resourceReceivers(elements[i]).any { it in resourceReceivers(elements[j]) }) {
                    return "${tagOf(comp.tech, comp.band)} contiguous carriers share receivers"
                }
            }
            return null
        }

        private data class Two(val a: Triple<Int, Int, Boolean>, val ea: List<List<Int>>, val c: Triple<Int, Int, Boolean>, val ec: List<List<Int>>)

        /** What [checkTwo] said, "" for null: [firstPassing] asks often. */
        private val checked = HashMap<Two, String>()

        /** Each reason [checked] holds, once: the same few sentences come back for thousands of pairs. */
        private val reasons = HashMap<String, String>()

        /** Forgets what [checkTwo] was asked. The plans stay; a later build asks again what it still needs. */
        fun release() {
            checked.clear()
            reasons.clear()
        }

        /** Null when two components' resources may share a row, else why not. */
        private fun checkTwo(a: Comp, ea: List<List<Int>>, c: Comp, ec: List<List<Int>>): String? =
            checked.getOrPut(Two(Triple(a.tech, a.band, a.ul), ea, Triple(c.tech, c.band, c.ul), ec)) {
                val same = a.tech == c.tech && a.band == c.band
                val reason = ea.firstNotNullOfOrNull { va -> ec.firstNotNullOfOrNull { vc -> if (same) checkSameBand(a, va, vc) else checkPair(a, va, c, vc) } }.orEmpty()
                if (reason.isEmpty()) "" else reasons.getOrPut(reason) { reason }
            }.ifEmpty { null }

        /** Null when the row of (component, resources per carrier) passes, else why not. */
        fun check(parts: List<Pair<Comp, List<List<Int>>>>): String? {
            for ((comp, elements) in parts) checkOne(comp, elements)?.let { return it }
            for (i in parts.indices) for (j in i + 1 until parts.size) {
                checkTwo(parts[i].first, parts[i].second, parts[j].first, parts[j].second)?.let { return it }
            }
            if (pllSharing.refuses(byBand(parts))) return "carriers of one band share a PLL while another is free"
            return null
        }

        /** (resources per component, lowered component indexes) or (null, why not) (res_endc.py plan). */
        fun plan(comps: List<Comp>, lower: Boolean): Triple<List<List<List<Int>>>?, List<Int>, String?> {
            val exact = ArrayList<List<List<Int>>?>()
            val reasons = ArrayList<String>()
            for (comp in comps) {
                val (values, reason) = translate(comp)
                exact.add(values)
                if (reason != null) reasons.add(reason)
            }
            if (reasons.isEmpty()) {
                val reason = check(comps.zip(exact.map { it!! }))
                if (reason == null) return Triple(exact.map { it!! }, emptyList(), null)
                reasons.add(reason)
            }
            if (!lower) return reassign(comps, exact, false, reasons[0])
            val flexible = comps.indices.filter { comps[it].tech == LTE_TECH && comps[it].band !in LOW_BANDS }
            for (count in 1..flexible.size) {
                for (chosen in ResourceTranslator.combinations(flexible, count)) {
                    val options = comps.indices.map { i ->
                        when {
                            i in chosen -> {
                                val shape = listOf(comps[i].band, 2, resourceShape(comps[i].resources[0]).second)
                                (candidates[shape] ?: emptyList()).map { listOf(stock.r31[it]) }
                            }
                            exact[i] != null -> listOf(exact[i]!!)
                            else -> emptyList()
                        }
                    }
                    val found = firstPassing(comps, options)
                    if (found != null) {
                        val lowered = chosen.filter { RfDescriptor.rxLayers(comps[it].descriptor.bytes) == 4 }
                        return Triple(found, lowered, null)
                    }
                }
            }
            return reassign(comps, exact, true, reasons[0])
        }

        /**
         * The row with the base's own resources on PLLs its bands do not share (res_endc.py reassign): each component
         * keeps its translated resources or takes the base's own of its band, RX count (the descriptor's layers) and
         * TX count (a contiguous component: one of the base's own resource lists of its band, DL class and TX count);
         * with [lower], a 4RX LTE mid/high-band component may also take a 2RX one. A translated resource keeps the
         * donor's PLLs, which can put two bands on one; 7A-7A-8A+n78A with UL on B8 comes out as B8 [63, 64] + TX 66
         * on PLL 0, n78 on PLL 1 and B7 [55, 58] on PLL 2.
         */
        private fun reassign(comps: List<Comp>, exact: List<List<List<Int>>?>, lower: Boolean, reason: String): Triple<List<List<List<Int>>>?, List<Int>, String?> {
            val options = ArrayList<List<List<List<Int>>>>()
            var count = 1L
            for ((i, comp) in comps.withIndex()) {
                if (comp.resources.isEmpty()) return Triple(null, emptyList(), reason)
                val choices = ArrayList<List<List<Int>>>()
                exact[i]?.let { choices.add(it) }
                val txCount = txPaths(comp.resources[0]).size
                if (comp.contiguous) {
                    choices.addAll(ownContiguous[listOf(comp.tech, comp.band, RfDescriptor.dlClass(comp.descriptor.bytes), txCount)] ?: emptyList())
                } else {
                    val layers = RfDescriptor.rxLayers(comp.descriptor.bytes)
                    choices.addAll((own[listOf(comp.tech, comp.band, layers, txCount)] ?: emptyList()).map { listOf(it) })
                    if (lower && comp.tech == LTE_TECH && comp.band !in LOW_BANDS && layers == 4) {
                        choices.addAll((own[listOf(comp.tech, comp.band, 2, txCount)] ?: emptyList()).map { listOf(it) })
                    }
                }
                if (choices.isEmpty()) return Triple(null, emptyList(), reason)
                options.add(choices)
                count *= choices.size
                if (count > REASSIGN_LIMIT) return Triple(null, emptyList(), reason)
            }
            val found = firstPassing(comps, options) ?: return Triple(null, emptyList(), reason)
            val lowered = comps.indices.filter { RfDescriptor.rxLayers(comps[it].descriptor.bytes) == 4 && rxPaths(found[it][0]).size == 2 }
            return Triple(found, lowered, null)
        }

        /**
         * The first combination in itertools.product order (last component fastest) that passes [check]. Every check is
         * of one component or of two, so a choice that fails with an earlier one is left with all that would follow it;
         * only [PllSharing] looks at the whole row.
         */
        private fun firstPassing(comps: List<Comp>, options: List<List<List<List<Int>>>>): List<List<List<Int>>>? {
            val fitting = comps.indices.map { i -> options[i].filter { checkOne(comps[i], it) == null } }
            val picked = ArrayList<List<List<Int>>>()
            fun search(i: Int): Boolean {
                if (i == comps.size) return !pllSharing.refuses(byBand(comps.zip(picked)))
                for (choice in fitting[i]) {
                    if ((0 until i).any { checkTwo(comps[it], picked[it], comps[i], choice) != null }) continue
                    picked.add(choice)
                    if (search(i + 1)) return true
                    picked.removeAt(i)
                }
                return false
            }
            return if (search(0)) picked else null
        }

        companion object {
            /**
             * Null when two carriers of one band, in two components of a row, hold the same receivers and PLL or none
             * in common (every stock row of 137 cards), else why not.
             */
            fun checkSameBand(comp: Comp, va: List<Int>, vc: List<Int>): String? =
                if (receiverRelation(va, vc) == null) "${tagOf(comp.tech, comp.band)} carriers share a PLL but not its receivers" else null
        }
    }

    /** A field 5.65 / 5.66 entry: the 5.61 indexes of a contiguous component's carriers (res_endc.py encode_list). */
    private fun encodeList(indexes: List<Int>): ByteArray {
        val packed = concat(indexes.map { encodeVarint(it.toLong()) })
        return byteArrayOf(0x0a) + encodeVarint(packed.size.toLong()) + packed
    }

    /**
     * Appends entries of field [number] after its last one or, when the message has none, after the last entry of the
     * first field of [after] it holds (res_endc.py insert_repeated_at).
     */
    private fun insertRepeatedAt(data: ByteArray, number: Int, payloads: List<ByteArray>, after: List<Int>): ByteArray {
        val entries = protobufFields(data)
        val own = entries.filter { it.number == number }
        val position = if (own.isNotEmpty()) {
            own.last().end
        } else {
            val anchor = after.firstOrNull { n -> entries.any { it.number == n } } ?: throw IllegalStateException("cannot place field $number")
            entries.last { it.number == anchor }.end
        }
        val encoded = concat(payloads.map { encodeVarint((number.toLong() shl 3) or 2) + encodeVarint(it.size.toLong()) + it })
        return data.copyOfRange(0, position) + encoded + data.copyOfRange(position, data.size)
    }

    /** 5.65 or 5.66: the resource list a contiguous NR descriptor indexes (DL class C / D). */
    private fun contiguousList(d: ByteKey): Int = if (RfDescriptor.dlClass(d.bytes) == 3) 65 else 66

    /** The resources of a row's components, per carrier; null when a contiguous list is missing (res_endc.py component_resources). */
    internal fun componentResources(comps: List<Comp>): List<List<List<Int>>>? =
        if (comps.any { it.resources.isEmpty() }) null else comps.map { it.resources }

    /**
     * Appends descriptors (6.1), mappings (6.3), resources (5.31, 5.61), contiguous resource lists (5.65, 5.66) and
     * route rows to a card, leaving every original entry where it is (res_endc.py RouteBuilder).
     */
    internal class RouteBuilder(val card: Card) {
        val descriptors = card.descriptors.toMutableList()
        val mappings = card.mappings.toMutableList()
        val tables: Map<Int, MutableList<List<Int>>> = linkedMapOf(
            31 to card.r31.toMutableList(), 61 to card.r61.toMutableList(),
            65 to card.r65.toMutableList(), 66 to card.r66.toMutableList(),
        )
        private val lookups: Map<Int, HashMap<List<Int>, Int>> = tables.mapValues { (_, table) ->
            HashMap<List<Int>, Int>().also { lookup -> table.forEachIndexed { i, v -> lookup.putIfAbsent(v, i) } }
        }
        private val descriptorLookup = HashMap<ByteKey, Int>().also { lookup -> descriptors.forEachIndexed { i, d -> lookup.putIfAbsent(d, i) } }
        private val mappingLookup = HashMap<Pair<ByteKey, Int>, Int>().also { lookup ->
            mappings.forEachIndexed { i, (a, b) -> lookup.putIfAbsent(descriptors[a] to b, i) }
        }
        val rows = LinkedHashMap<Int, MutableList<List<Int>>>().also { out -> card.rows.forEach { (n, t) -> out[n] = t.toMutableList() } }
        val appended = LinkedHashMap<Int, MutableList<List<Int>>>()

        private fun indexOf(number: Int, item: List<Int>): Int {
            val lookup = lookups.getValue(number)
            return lookup[item] ?: run {
                val table = tables.getValue(number)
                table.add(item)
                (table.size - 1).also { lookup[item] = it }
            }
        }

        /** The route ID (mapping) of descriptor [d] on the resources [elements] (one per carrier). */
        fun routeId(d: ByteKey, elements: List<List<Int>>): Int {
            val b = if (RfDescriptor.contiguousNr(d.bytes)) {
                indexOf(contiguousList(d), elements.map { indexOf(61, it) })
            } else {
                indexOf(if (RfDescriptor.tech(d.bytes) == NR_TECH) 61 else 31, elements[0])
            }
            return mappingLookup[d to b] ?: run {
                val a = descriptorLookup[d] ?: run {
                    descriptors.add(d)
                    (descriptors.size - 1).also { descriptorLookup[d] = it }
                }
                mappings.add(a to b)
                (mappings.size - 1).also { mappingLookup[d to b] = it }
            }
        }

        /** Inserts a row where it sorts by [key] (after the rows of an equal key) and returns it. */
        fun addRow(
            number: Int,
            rowDescriptors: List<ByteKey>,
            resources: List<List<List<Int>>>,
            terminator: Int,
            key: (List<Int>, List<ByteKey>, List<Pair<Int, Int>>) -> List<Int>,
        ): List<Int> {
            val row = rowDescriptors.indices.map { routeId(rowDescriptors[it], resources[it]) } + terminator
            val table = rows.getOrPut(number) { mutableListOf() }
            val keys = table.map { key(it, descriptors, mappings) }
            table.add(upperBound(keys, key(row, descriptors, mappings)), row)
            appended.getOrPut(number) { mutableListOf() }.add(row)
            return row
        }

        fun field6(): ByteArray = replaceFields(
            card.top6,
            mapOf(
                1 to concat(descriptors.map { it.bytes }), 2 to descriptors.size.toLong(),
                3 to concat(mappings.map { (a, b) -> u16Row(listOf(a, b)) }), 4 to mappings.size.toLong(),
            ),
        )

        /**
         * Field 5 with the appended rows, resources and lists. A route table the card lacks goes after the highest
         * table below it of its family ([families]: the field numbers of each kind of table).
         */
        fun field5(families: List<List<Int>>): ByteArray {
            val entries = protobufFields(card.field5)
            val present = entries.map { it.number }.toSet()
            val replacements = LinkedHashMap<Int, Any>()
            val inserts = ArrayList<Triple<Int, Int, ByteArray>>()
            for (number in appended.keys.sorted()) {
                val payload = concat(rows.getValue(number).map(::u16Row))
                if (number in present) {
                    replacements[number] = payload
                    continue
                }
                val family = families.first { number in it }
                val lowerFields = family.filter { n -> n < number && (n in present || inserts.any { it.second == n }) }
                check(lowerFields.isNotEmpty()) { "cannot place new route field $number" }
                inserts.add(Triple(lowerFields.max(), number, payload))
            }
            val r31 = tables.getValue(31)
            val r61 = tables.getValue(61)
            val r65 = tables.getValue(65)
            val r66 = tables.getValue(66)
            if (r31.size > card.r31.size) replacements[32] = r31.size.toLong()
            if (r61.size > card.r61.size) replacements[62] = r61.size.toLong()
            var field5 = if (replacements.isNotEmpty()) replaceFields(card.field5, replacements) else card.field5
            for ((existing, number, payload) in inserts) field5 = RfCardGenerator.insertAfter(field5, existing, number, payload)
            if (r31.size > card.r31.size) field5 = RfCardGenerator.insertRepeatedAfter(field5, 31, r31.drop(card.r31.size).map(::encodeResource))
            if (r61.size > card.r61.size) field5 = RfCardGenerator.insertRepeatedAfter(field5, 61, r61.drop(card.r61.size).map(::encodeResource))
            if (r65.size > card.r65.size) field5 = insertRepeatedAt(field5, 65, r65.drop(card.r65.size).map(::encodeList), listOf(62, 61))
            if (r66.size > card.r66.size) field5 = insertRepeatedAt(field5, 66, r66.drop(card.r66.size).map(::encodeList), listOf(65, 62, 61))
            return field5
        }

        /** Throws when [check] (the rebuilt card) changed an original descriptor, mapping, resource, list or row. */
        fun checkOriginal(check: Card) {
            check(check.descriptors.take(card.descriptors.size) == card.descriptors && check.mappings.take(card.mappings.size) == card.mappings) {
                "original descriptors or mappings changed"
            }
            check(check.r31.take(card.r31.size) == card.r31 && check.r61.take(card.r61.size) == card.r61) { "original 5.31 / 5.61 resources changed" }
            check(check.r65.take(card.r65.size) == card.r65 && check.r66.take(card.r66.size) == card.r66) { "original 5.65 / 5.66 resource lists changed" }
            for ((number, table) in card.rows) {
                val added = appended[number] ?: emptyList<List<Int>>()
                check((check.rows[number] ?: emptyList()).filter { it !in added } == table) { "original route field $number changed" }
            }
            for (number in appended.keys) check(check.rows[number] == rows[number]) { "route field $number did not come out as built" }
        }
    }

    /** The base EN-DC record a new one takes its card-specific property indexes from (res_endc.py reference_property). */
    private fun referenceProperty(newBgs: List<ByteKey>, records: List<Pair<List<ByteKey>, ByteKey>>): ByteKey {
        fun nrOf(bgs: List<ByteKey>) = bgs.filter { bgGet(it, "tech") == 2 }.map { bgGet(it, "band") }.sorted()
        fun lteOf(bgs: List<ByteKey>) = bgs.filter { bgGet(it, "tech") == 1 }.map { bgGet(it, "band") }.toSet()
        fun ulOf(bgs: List<ByteKey>) = bgs.filter { bgGet(it, "ul_bw_class") != 0 }.map { bgGet(it, "tech") }.sorted()
        val nr = nrOf(newBgs)
        val lte = lteOf(newBgs)
        val ul = ulOf(newBgs)
        var best: Pair<Pair<Int, Int>, ByteKey>? = null
        for ((bgs, prop) in records) {
            val score = (8 * (if (nrOf(bgs) == nr) 1 else 0) + 4 * (if (bgs.size == newBgs.size) 1 else 0) + 2 * (if (ulOf(bgs) == ul) 1 else 0)) to
                lte.intersect(lteOf(bgs)).size
            if (best == null || score.first > best.first.first || (score.first == best.first.first && score.second > best.first.second)) {
                best = score to prop
            }
        }
        return best!!.second
    }

    class Variant(
        val donorRecordIndex: Int,
        val rrcExpression: String,
        val field: Int,
        val donorRow: Int,
        val finalRow: Int,
        val loweredBands: List<Int>,
        /** The donor it came from in a merged build ([mergeSummaries]); empty otherwise. */
        val donorCard: String = "",
    )

    class Dropped(val target: String, val donorRecordIndex: Int, val expression: String, val reason: String) {
        override fun toString(): String = "$target record $donorRecordIndex ($expression): $reason"
    }

    /** res_endc.py add_endc's report. */
    class Summary(
        val endcBefore: Int,
        val endcAdded: Int,
        val endcAfter: Int,
        val loweredRecords: Int,
        val targets: Map<String, List<Variant>>,
        val dropped: List<Dropped>,
        val routeRowsAppended: Map<Int, Int> = emptyMap(),
        val bandGroupsBefore: Int = 0,
        val bandGroupsAfter: Int = 0,
        val propertiesBefore: Int = 0,
        val propertiesAfter: Int = 0,
        val lteResourcesAfter: Int = 0,
        val nrResourcesBefore: Int = 0,
        val nrResourcesAfter: Int = 0,
        val descriptorsAfter: Int = 0,
        val mappingsAfter: Int = 0,
        /** Donor → records it added, in a merged build. */
        val addedByDonor: Map<String, Int> = emptyMap(),
        /** Donor → why its EN-DC combos were left out ([NO_ENDC] when the base card has none to extend). */
        val skippedDonors: Map<String, String> = emptyMap(),
    )

    /**
     * [add]'s reports of several donors, in the order they ran, as one (res_endc.py merge_endc_reports); a single one
     * is returned as it is. A record left out with one donor counts once, and not at all when another donor gave it.
     * [skipped] holds the donors whose EN-DC step failed; when none ran, [endcBefore] is the base card's count.
     */
    fun mergeSummaries(reports: List<Pair<String, Summary>>, skipped: Map<String, String> = emptyMap(), endcBefore: Int = 0): Summary {
        if (reports.size == 1 && skipped.isEmpty()) return reports[0].second
        if (reports.isEmpty()) return Summary(endcBefore, 0, endcBefore, 0, emptyMap(), emptyList(), skippedDonors = skipped)
        val first = reports.first().second
        val last = reports.lastOrNull { it.second.endcAdded > 0 }?.second ?: first
        val targets = LinkedHashMap<String, MutableList<Variant>>()
        val rows = java.util.TreeMap<Int, Int>()
        for ((card, report) in reports) {
            for ((target, variants) in report.targets) {
                targets.getOrPut(target) { mutableListOf() }.addAll(
                    variants.map { Variant(it.donorRecordIndex, it.rrcExpression, it.field, it.donorRow, it.finalRow, it.loweredBands, card) },
                )
            }
            report.routeRowsAppended.forEach { (number, count) -> rows[number] = (rows[number] ?: 0) + count }
        }
        val built = targets.values.flatten().map { it.rrcExpression }.toSet()
        return Summary(
            endcBefore = first.endcBefore,
            endcAdded = reports.sumOf { it.second.endcAdded },
            endcAfter = last.endcAfter,
            loweredRecords = reports.sumOf { it.second.loweredRecords },
            targets = targets,
            dropped = reports.flatMap { it.second.dropped }.filter { it.expression !in built && it.reason != ALREADY_THERE }.distinctBy { it.expression },
            routeRowsAppended = rows,
            bandGroupsBefore = first.bandGroupsBefore,
            bandGroupsAfter = last.bandGroupsAfter,
            propertiesBefore = first.propertiesBefore,
            propertiesAfter = last.propertiesAfter,
            lteResourcesAfter = last.lteResourcesAfter,
            nrResourcesBefore = first.nrResourcesBefore,
            nrResourcesAfter = last.nrResourcesAfter,
            descriptorsAfter = last.descriptorsAfter,
            mappingsAfter = last.mappingsAfter,
            addedByDonor = reports.associateTo(LinkedHashMap()) { it.first to it.second.endcAdded },
            skippedDonors = skipped,
        )
    }

    /**
     * Every EN-DC record of a card the generator could take (DL LTE / NR band groups, no contiguous NR) with the number
     * of the card's own EN-DC route rows its signature matches. A card whose records find no row of their own is read
     * with the wrong descriptor layout ([RfDescriptor]); the tests check this on every card of a firmware.
     */
    internal fun ownRowMatches(raw: ByteArray): List<Pair<String, Int>> {
        if (!hasEndc(raw)) return emptyList()
        val card = Card(raw)
        val rrc = Rrc(field(protobufFields(raw), 7).valueBytes)
        val index = HashMap<Pair<Int, List<List<Int>>>, Int>()
        for (number in ENDC_FIELDS) {
            for (row in card.rows[number] ?: emptyList()) {
                val key = number to sortedSignature(card.components(row).map { descriptorSignature(it.descriptor) })
                index[key] = (index[key] ?: 0) + 1
            }
        }
        return rrc.refs.indices.mapNotNull { k ->
            val bgs = rrc.record(k).first
            if (bgs.any { bgGet(it, "tech") !in setOf(1, 2) || bgGet(it, "dl_bw_class") == 0 }) return@mapNotNull null
            if (bgs.any { bgGet(it, "tech") == 2 && nrClassReason(it, RfDescriptor.isKi(card.descriptors[0].bytes)) != null }) return@mapNotNull null
            val number = ENDC_TABLE_FOR_COMPONENTS[bgs.size] ?: return@mapNotNull null
            recordExpression(bgs) to (index[number to sortedSignature(bgs.map(::bgSignature))] ?: 0)
        }
    }

    private const val ALREADY_THERE = "lowered to a sub-variant that is already there"

    /** res_endc.py NOT_OWN_GROUP: [Own]'s refusal of a record with a band group the build does not have. */
    internal const val NOT_OWN_GROUP = "a band group none of the phone's own cards gives"

    /**
     * What a build holds of its own (res_endc.py own_combos): the band sets ([bandSet]) of its EN-DC records (of its
     * NR-CA records, read with [NRCA_RRC]) and its band groups (7.1). Given to [add] or [RfCardNrca.add], a donor
     * record goes in only when the build has no record of its bands and every band group of it is one the build has:
     * no record of bands the phone's own cards combine is added to, and no band comes to be used in a way they do not
     * use it. [RfCardGenerator.generate] gives the build before a card of another phone (fiveGNewBandsOnly). It is
     * about every band set but those in [whole], or, when [held] is given, about those in it alone; of any other
     * every record goes in as without this. [FiveGAddBack] gives band sets back that way, some at a time, and what its
     * test found the modem could not run stays held.
     */
    class Own internal constructor(
        val bandSets: Set<Set<Pair<Int, Int>>>,
        val groups: Set<ByteKey>,
        val whole: Set<Set<Pair<Int, Int>>> = emptySet(),
        val held: Set<Set<Pair<Int, Int>>>? = null,
    ) {
        /** res_endc.py own_limits. */
        private fun limits(bands: Set<Pair<Int, Int>>): Boolean = if (held != null) bands in held else bands !in whole

        /** res_endc.py own_refuses: [bgs] are kept out for their bands alone. */
        internal fun refuses(bgs: List<ByteKey>): Boolean = bandSet(bgs).let { limits(it) && it in bandSets }

        /** res_endc.py own_refuses_groups: [bgs] are kept out for a band group the build does not have ([fitter]'s). */
        internal fun refusesGroups(bgs: List<ByteKey>, fitter: Fitter): Boolean = limits(bandSet(bgs)) && bgs.any { fitter.fit(it) !in groups }
    }

    /** res_endc.py band_set: the bands of a record, LTE (1) and NR (2) apart, whatever their class, bandwidth and layers. */
    fun bandSet(bgs: List<ByteKey>): Set<Pair<Int, Int>> = bgs.map { bgGet(it, "tech") to bgGet(it, "band") }.toSet()

    /** res_endc.py band_set_name: a band set as one word, "b3+n41", LTE before NR, each by band. */
    fun bandSetName(bands: Set<Pair<Int, Int>>): String =
        bands.sortedWith(compareBy({ it.first }, { it.second })).joinToString("+") { (tech, band) -> "${if (tech == 1) "b" else "n"}$band" }

    /** res_endc.py parse_band_set: [bandSetName]'s word as a band set. */
    fun parseBandSet(name: String): Set<Pair<Int, Int>> = name.split('+').map { part ->
        require(part.length > 1 && part[0] in "bn" && part.drop(1).all(Char::isDigit)) { "not a band set: $name" }
        (if (part[0] == 'b') 1 else 2) to part.drop(1).toInt()
    }.toSet()

    /** [Own] of the RES [raw]: of its EN-DC records, or with [nrca] of its NR-CA records; [whole] and [held] as [Own]'s. */
    fun own(
        raw: ByteArray,
        nrca: Boolean = false,
        whole: Set<Set<Pair<Int, Int>>> = emptySet(),
        held: Set<Set<Pair<Int, Int>>>? = null,
    ): Own {
        val rrc = Rrc(field(protobufFields(raw), 7).valueBytes, if (nrca) NRCA_RRC else ENDC_RRC)
        return Own(rrc.refs.indices.map { bandSet(rrc.record(it).first) }.toSet(), (0 until rrc.bgCount).map(rrc::bg).toSet(), whole, held)
    }

    /**
     * res_endc.py fitted_group: a donor's band group as it goes into the base card, whose band groups these are. UL QAM
     * index and TX count are the base's own for the band (of its first band group of that band with UL as this one has
     * it, else its first of that band).
     */
    internal class Fitter(baseBgs: List<ByteKey>) {
        private val byBand = HashMap<Pair<Int, Int>, MutableList<ByteKey>>()

        init {
            baseBgs.forEach { byBand.getOrPut(bgGet(it, "tech") to bgGet(it, "band")) { mutableListOf() }.add(it) }
        }

        fun fit(original: ByteKey): ByteKey {
            var bg = original
            val same = byBand[bgGet(bg, "tech") to bgGet(bg, "band")].orEmpty()
            val pick = same.filter { (bgGet(it, "ul_bw_class") > 0) == (bgGet(bg, "ul_bw_class") > 0) }.ifEmpty { same }
            if (pick.isNotEmpty()) {
                bg = bgSet(bg, "ul_qam_cap_index", bgGet(pick[0], "ul_qam_cap_index"))
                bg = bgSet(bg, "num_tx_meeting_combo_pc", bgGet(pick[0], "num_tx_meeting_combo_pc"))
            }
            return bg
        }
    }

    /** res_endc.py NO_ENDC / NO_DONOR_ENDC: [add]'s refusal when a card has no EN-DC table at all. */
    const val NO_ENDC = "the base card has no EN-DC combos"
    const val NO_DONOR_ENDC = "the donor card has no EN-DC combos"

    /** res_endc.py has_endc: whether a RES has an EN-DC table (RRC field 7.9); some cards have LTE CA but no EN-DC. */
    fun hasEndc(raw: ByteArray): Boolean = protobufFields(field(protobufFields(raw), 7).valueBytes).any { it.number == 9 }

    /** res_endc.py endc_count: the EN-DC records of a RES, 0 for a card without an EN-DC table. */
    fun endcCount(raw: ByteArray): Int =
        protobufFields(field(protobufFields(raw), 7).valueBytes).firstOrNull { it.number == 9 }?.valueVarint?.toInt() ?: 0

    private class Planned(
        val target: String,
        val donorRecordIndex: Int,
        val expression: String,
        val field: Int,
        val donorRow: Int,
        val descriptors: List<ByteKey>,
        var resources: List<List<List<Int>>>,
        val terminator: Int,
        val bgs: List<ByteKey>,
        val prop: ByteKey,
        val loweredBands: List<Int>,
    ) {
        var row: List<Int>? = null
        var finalRow = -1
    }

    /**
     * The RES [raw] (the base card, possibly with LTE combos added) with the donor's EN-DC combos of the given bands
     * that the base lacks (res_endc.py add_endc); [lteBands] / [nrBands] null take every band. [stockRaw] is the base card as shipped.
     * With [own], only records of bands the build has none of, made of its band groups ([Own]). Throws
     * [IllegalArgumentException] on a card it cannot read ([NO_ENDC] / [NO_DONOR_ENDC] when either has no EN-DC table:
     * nothing is added to a card that has none) and [IllegalStateException] when its own checks fail.
     */
    fun add(
        raw: ByteArray,
        stockRaw: ByteArray,
        donorRaw: ByteArray,
        cmnRaw: ByteArray,
        lteBands: List<Int>? = DEFAULT_LTE_BANDS,
        nrBands: List<Int>? = DEFAULT_NR_BANDS,
        lower: Boolean = false,
        translators: Translators? = null,
        donorCard: String = "",
        own: Own? = null,
    ): Pair<ByteArray, Summary> {
        if (!hasEndc(raw)) throw IllegalArgumentException(NO_ENDC)
        if (!hasEndc(donorRaw)) throw IllegalArgumentException(NO_DONOR_ENDC)
        val card = Card(raw)
        val stock = Card(stockRaw)
        val donor = Card(donorRaw)
        val rrcRaw = field(protobufFields(raw), 7).valueBytes
        val rrc = Rrc(rrcRaw)
        val donorRrc = Rrc(field(protobufFields(donorRaw), 7).valueBytes)
        val translator = if (translators == null || donorCard.isEmpty()) Translator(stock, donor, cmnRaw)
        else translators.byDonor.getOrPut(donorCard) { Translator(stock, donor, cmnRaw) } as Translator
        val ki = RfDescriptor.isKi(card.descriptors[0].bytes)

        val baseRecords = rrc.refs.indices.map { rrc.record(it) }
        val fitter = Fitter((0 until rrc.bgCount).map(rrc::bg))
        // With several donors, [raw] already has what the earlier ones added: those records are skipped one by one,
        // while a combo the base card shipped with is left as it is.
        val stockRrc = Rrc(field(protobufFields(stockRaw), 7).valueBytes)
        val stockRecords = stockRrc.refs.indices.map { stockRrc.record(it) }
        val baseNames = stockRecords.map { recordName(it.first) }.toSet()
        val earlierSigs = baseRecords.drop(stockRecords.size).map { r -> sortedSignature(r.first.map(::bgSignature)) }.toSet()
        val baseSigs = baseRecords.map { r -> sortedSignature(r.first.map(::bgSignature)) }.toSet()
        val donorIndex = HashMap<Pair<Int, List<List<Int>>>, MutableList<Int>>()
        for (number in ENDC_FIELDS) {
            for ((i, row) in (donor.rows[number] ?: emptyList()).withIndex()) {
                val sig = sortedSignature(donor.components(row).map { descriptorSignature(it.descriptor) })
                donorIndex.getOrPut(number to sig) { mutableListOf() }.add(i)
            }
        }

        val planned = ArrayList<Planned>()
        val dropped = ArrayList<Dropped>()
        val addedSigs = HashSet<List<List<Int>>>()
        for (k in donorRrc.refs.indices) {
            val (bgs, prop) = donorRrc.record(k)
            val name = recordName(bgs)
            if (name in baseNames) continue
            if (own != null && own.refuses(bgs)) continue
            if (!bgs.all { bg -> (if (bgGet(bg, "tech") == 1) lteBands else nrBands)?.contains(bgGet(bg, "band")) ?: true }) continue
            val expression = recordExpression(bgs)
            fun drop(reason: String) = dropped.add(Dropped(name, k, expression, reason))
            if (bgs.any { bgGet(it, "tech") !in setOf(1, 2) || bgGet(it, "dl_bw_class") == 0 }) {
                drop("a component is not a DL LTE or NR band group")
                continue
            }
            val classReason = bgs.filter { bgGet(it, "tech") == 2 }.firstNotNullOfOrNull { nrClassReason(it, ki) }
            if (classReason != null) {
                drop(classReason)
                continue
            }
            val number = ENDC_TABLE_FOR_COMPONENTS[bgs.size]
            var signature = sortedSignature(bgs.map(::bgSignature))
            if (signature in earlierSigs) continue
            val hits = if (number == null) emptyList() else donorIndex[number to signature] ?: emptyList()
            if (hits.size != 1) {
                drop("${if (hits.isEmpty()) "no" else hits.size.toString()} donor rows match")
                continue
            }
            val donorRow = donor.rows.getValue(number!!)[hits[0]]
            val comps = donor.components(donorRow)
            val (resources, lowered, reason) = translator.planRow(listOf(number, hits[0]), comps, lower)
            if (resources == null) {
                drop(reason!!)
                continue
            }
            val descriptors = comps.map { it.descriptor }.toMutableList()
            val newBgs = bgs.toMutableList()
            val loweredBands = ArrayList<Int>()
            if (lowered.isNotEmpty()) {
                val used = HashSet<Int>()
                for (i in lowered) {
                    val sig = descriptorSignature(descriptors[i])
                    val j = newBgs.indices.firstOrNull { j ->
                        j !in used && bgSignature(newBgs[j]) == sig && bgGet(newBgs[j], "dl_ant") in LOWER_ANTENNAS
                    } ?: break
                    used.add(j)
                    newBgs[j] = bgSet(newBgs[j], "dl_ant", LOWER_ANTENNAS.getValue(bgGet(newBgs[j], "dl_ant")))
                    descriptors[i] = ByteKey(RfDescriptor.atTwoLayers(descriptors[i].bytes))
                    loweredBands.add(comps[i].band)
                }
                if (loweredBands.size != lowered.size) {
                    drop("a lowered component has no 2-layer form")
                    continue
                }
                signature = sortedSignature(newBgs.map(::bgSignature))
            }
            if (own != null && own.refusesGroups(newBgs, fitter)) {
                drop(NOT_OWN_GROUP)
                continue
            }
            if (signature in baseSigs || signature in addedSigs) {
                drop(ALREADY_THERE)
                continue
            }
            addedSigs.add(signature)
            planned.add(
                Planned(
                    name, k, recordExpression(newBgs), number, hits[0], descriptors, resources,
                    donorRow.last(), newBgs, prop, loweredBands,
                ),
            )
        }

        if (planned.isEmpty()) {
            return raw to Summary(rrc.refs.size, 0, rrc.refs.size, 0, emptyMap(), dropped)
        }

        // Route side.
        // The modem matches an EN-DC record to its route row by the descriptors, so a second row with the same ones
        // would make that match ambiguous. When the base card already has a row for them, or an earlier record here
        // added one, the record takes that row, as an LTE donor's does (the first one's row stays).
        // Some cards hold two rows with the same descriptors but for byte 11; no stock record uses such a pair (one in
        // some 37,000 on the OnePlus 15 and 15R), so a record for those descriptors is left out rather than made ambiguous.
        val routeBySig = HashMap<Pair<Int, List<List<Int>>>, List<Int>>()
        val sigCount = HashMap<Pair<Int, List<List<Int>>>, Int>()
        val rowResources = HashMap<List<Int>, List<List<List<Int>>>?>()
        for (number in ENDC_FIELDS) {
            for (row in card.rows[number] ?: emptyList()) {
                val comps = card.components(row)
                val key = number to sortedSignature(comps.map { descriptorSignature(it.descriptor) })
                routeBySig.putIfAbsent(key, row)
                sigCount[key] = (sigCount[key] ?: 0) + 1
                if (row !in rowResources) rowResources[row] = componentResources(comps)
            }
        }
        val kept = ArrayList<Planned>()
        for (plan in planned) {
            val key = plan.field to sortedSignature(plan.descriptors.map(::descriptorSignature))
            val count = sigCount[key] ?: 0
            if (count > 1) {
                dropped.add(Dropped(plan.target, plan.donorRecordIndex, plan.expression, "the base card has $count route rows for these descriptors"))
                continue
            }
            val existing = routeBySig[key]
            if (existing != null) {
                val resources = rowResources[existing]
                if (resources == null) {
                    dropped.add(Dropped(plan.target, plan.donorRecordIndex, plan.expression, "the base card's row for these descriptors has no contiguous resource list"))
                    continue
                }
                plan.row = existing
                plan.resources = resources
            }
            kept.add(plan)
        }
        planned.retainAll(kept.toSet())
        if (planned.isEmpty()) {
            return raw to Summary(rrc.refs.size, 0, rrc.refs.size, 0, emptyMap(), dropped)
        }

        for (number in ENDC_FIELDS) {
            val table = card.rows[number] ?: emptyList()
            check(inOrder(table.map { rowKey(it, card.descriptors, card.mappings) })) { "base EN-DC field $number is not in order; cannot insert rows into it" }
        }
        val builder = RouteBuilder(card)
        for (plan in planned) {
            if (plan.row != null) continue
            val row = builder.addRow(plan.field, plan.descriptors, plan.resources, plan.terminator, ::rowKey)
            plan.row = row
            routeBySig[plan.field to sortedSignature(plan.descriptors.map(::descriptorSignature))] = row
            rowResources[row] = plan.resources
        }
        val appended = builder.appended
        val newField6 = builder.field6()
        val field5 = builder.field5(listOf(ENDC_FIELDS))

        // RRC side.
        fun <T> indexOf(table: MutableList<T>, lookup: HashMap<T, Int>, item: T): Int =
            lookup[item] ?: run {
                table.add(item)
                (table.size - 1).also { lookup[item] = it }
            }
        val bgList = (0 until rrc.bgCount).map(rrc::bg).toMutableList()
        val bgLookup = HashMap<ByteKey, Int>()
        bgList.forEachIndexed { i, bg -> bgLookup.putIfAbsent(bg, i) }
        val props = rrc.props.toMutableList()
        val propLookup = HashMap<ByteKey, Int>()
        props.forEachIndexed { i, p -> propLookup.putIfAbsent(p, i) }
        val segments = LinkedHashMap<Int, MutableList<List<Int>>>()
        rrc.segments.forEach { (n, t) -> segments[n] = t.toMutableList() }
        val refs = rrc.refs.toMutableList()
        for (plan in planned) {
            val ids = plan.bgs.map { indexOf(bgList, bgLookup, fitter.fit(it)) }
            val ref = referenceProperty(plan.bgs, stockRecords).bytes
            val prop = ByteKey(plan.prop.bytes.copyOfRange(0, 4) + ref.copyOfRange(4, 10) + plan.prop.bytes.copyOfRange(10, 12))
            val propIndex = indexOf(props, propLookup, prop)
            val segment = segments.getOrPut(ids.size) { mutableListOf() }
            segment.add(ids)
            refs.add(segment.size - 1 to propIndex)
        }
        val (index, offsets) = rrc.encodeSegments(segments)
        val newRrc = replaceFields(
            rrcRaw,
            mapOf(
                1 to concat(bgList.map { it.bytes }),
                5 to concat(refs.map { (a, b) -> u16Row(listOf(a, b)) }),
                9 to refs.size.toLong(),
                14 to u16Row(index),
                15 to concat(offsets.map { encodeVarint(it.toLong()) }),
                16 to concat(props.map { it.bytes }),
            ),
        )
        val newRaw = replaceFields(raw, mapOf(5 to field5, 6 to newField6, 7 to newRrc))

        // res_endc.py add_endc's validation, check for check.
        val checkCard = Card(newRaw)
        val checkRrc = Rrc(newRrc)
        builder.checkOriginal(checkCard)
        for (number in LTE_FIELDS + NRCA_FIELDS) check(checkCard.rows[number] == card.rows[number]) { "route field $number changed" }
        for (number in ENDC_FIELDS) {
            val rows = checkCard.rows[number] ?: emptyList()
            check(inOrder(rows.map { rowKey(it, checkCard.descriptors, checkCard.mappings) })) { "EN-DC field $number is out of order" }
        }
        check(rrc.refs.indices.map { checkRrc.record(it) } == baseRecords) { "original EN-DC records changed" }
        protobufFields(rrcRaw).zip(protobufFields(newRrc)).forEach { (old, new) ->
            check(old.number in setOf(1, 5, 9, 14, 15, 16) || old.sameValue(new)) { "RRC field ${old.number} changed" }
        }
        check(checkRrc.bgs.copyOfRange(0, rrc.bgs.size).contentEquals(rrc.bgs)) { "original NR band groups changed" }
        val sigRows = HashMap<Pair<Int, List<List<Int>>>, MutableList<Int>>()
        for (number in ENDC_FIELDS) {
            for ((i, row) in (checkCard.rows[number] ?: emptyList()).withIndex()) {
                val sig = sortedSignature(row.dropLast(1).map { descriptorSignature(checkCard.descriptors[checkCard.mappings[it].first]) })
                sigRows.getOrPut(number to sig) { mutableListOf() }.add(i)
            }
        }
        for (k in rrc.refs.size until checkRrc.refs.size) {
            val bgs = checkRrc.record(k).first
            val number = ENDC_TABLE_FOR_COMPONENTS.getValue(bgs.size)
            val hits = sigRows[number to sortedSignature(bgs.map(::bgSignature))] ?: emptyList<Int>()
            check(hits.size == 1) { "EN-DC record $k (${recordExpression(bgs)}) matches ${hits.size} route rows" }
        }
        for (plan in planned) {
            val table = checkCard.rows.getValue(plan.field)
            val row = plan.row!!
            val at = table.indexOf(row)
            val keys = table.map { rowKey(it, checkCard.descriptors, checkCard.mappings) }
            var position = lowerBound(keys, keys[at])
            while (position < keys.size && keys[position] == keys[at] && position != at) position++
            check(position == at) { "EN-DC row of ${plan.target} would not be found by the modem's search" }
            check(componentResources(checkCard.components(row)) == plan.resources) { "EN-DC route mismatch for ${plan.target}" }
            plan.finalRow = at
        }

        val targets = LinkedHashMap<String, MutableList<Variant>>()
        for (plan in planned) {
            targets.getOrPut(plan.target) { mutableListOf() }.add(
                Variant(plan.donorRecordIndex, plan.expression, plan.field, plan.donorRow, plan.finalRow, plan.loweredBands),
            )
        }
        return newRaw to Summary(
            endcBefore = rrc.refs.size,
            endcAdded = planned.size,
            endcAfter = refs.size,
            loweredRecords = planned.count { it.loweredBands.isNotEmpty() },
            targets = targets,
            dropped = dropped,
            routeRowsAppended = appended.keys.sorted().associateWithTo(LinkedHashMap()) { appended.getValue(it).size },
            bandGroupsBefore = rrc.bgCount,
            bandGroupsAfter = bgList.size,
            propertiesBefore = rrc.props.size,
            propertiesAfter = props.size,
            lteResourcesAfter = builder.tables.getValue(31).size,
            nrResourcesBefore = card.r61.size,
            nrResourcesAfter = builder.tables.getValue(61).size,
            descriptorsAfter = builder.descriptors.size,
            mappingsAfter = builder.mappings.size,
        )
    }

    private fun u16Row(values: List<Int>): ByteArray {
        val out = ByteArray(values.size * 2)
        values.forEachIndexed { i, v -> putU16le(out, i * 2, v) }
        return out
    }

    private fun concat(parts: List<ByteArray>): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var pos = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, pos, p.size)
            pos += p.size
        }
        return out
    }
}
