package im.hiroki.rfcardstudio.rfcard

/**
 * The LTE single-radio resources of RES field 5 and the choice of one for each component of a new route row.
 * Ported from qcom-rfcard-efs-override (GPL-3.0) tools/res_twca_routes.py (LOW_BANDS, resource_values,
 * encode_resource, lte_resources, resource_paths, resource_shape, route_usage, top_path, ResourceTranslator).
 *
 * A route ID is a field 6.3 mapping (bg_info_idx, sr_rsrc_idx). The first index is a field 6.1 descriptor; the second
 * indexes field 5.31 (QSH trace 2026-12-15: LTE reads 5.31, NR 5.61; 5.32 counts 5.31). A 5.31 entry is an outer
 * field 1 holding an inner field 1 of 18 packed varints: the pairs at v[2], v[4], v[6], v[8] are the RX0–3 sig_paths
 * and those at v[10] and v[12] TX0–1, each the path's low byte and then its high byte ([slotPath]); 255, 255 is an
 * unused slot. The sig_paths are the card's own numbering, so a donor's resource is never copied.
 */

/** Where a resource's sig_paths begin: four RX slots, then two TX slots, two values each. */
internal val RX_SLOTS = 2 until 10 step 2
internal val TX_SLOTS = 10 until 14 step 2
internal val PATH_SLOTS = 2 until 14 step 2

/** Whether the slot at [k] names a path: 255, 255 names none. */
internal fun slotUsed(values: List<Int>, k: Int): Boolean = values[k] != 255 || values[k + 1] != 255

/**
 * The sig_path of the slot at [k]: two bytes, low first. Up to 1.4.8 only the low byte was taken for the path, and the
 * high one for a value that goes with it. That reads the OnePlus 13's 0542 right, whose 201 paths end at 220, and no
 * card with more: the OnePlus 15's 0305 has 418 paths up to 970, n41 transmits on 316 (60, 1) and B8 receives on 60
 * (60, 0), and a translated n41 resource came out with B8's receive path for its TX (found 2026-12-18; a China
 * OnePlus 15's modem crashed five times after such a build was written). The checks against the cmn looked up the
 * low byte too, another path or none.
 */
internal fun slotPath(values: List<Int>, k: Int): Int = values[k] or (values[k + 1] shl 8)

internal fun setSlotPath(values: MutableList<Int>, k: Int, path: Int) {
    values[k] = path and 0xFF
    values[k + 1] = path shr 8
}

/** LTE bands below 1 GHz (res_twca_routes.py LOW_BANDS): their path pairs do not count against a translated row. */
val LOW_BANDS: Set<Int> = setOf(5, 8, 12, 13, 14, 17, 18, 19, 20, 26, 28, 29, 71)

/** A field 5.31 entry's 18 values (res_twca_routes.py resource_values). */
fun resourceValues(entry: ByteArray): List<Int> {
    val outer = field(protobufFields(entry), 1).valueBytes
    val packed = field(protobufFields(outer), 1).valueBytes
    val values = ArrayList<Int>()
    var pos = 0
    while (pos < packed.size) {
        var value = 0L
        var shift = 0
        while (true) {
            if (pos >= packed.size || shift >= 35) throw IllegalArgumentException("invalid varint in a 5.31 entry")
            val byte = packed[pos++].toInt() and 0xFF
            value = value or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) break
            shift += 7
        }
        values.add(value.toInt())
    }
    if (values.size != 18) throw IllegalArgumentException("resource entry has ${values.size} values instead of 18")
    return values
}

/** res_twca_routes.py encode_resource: the payload of one field 5.31. */
fun encodeResource(values: List<Int>): ByteArray {
    val packed = values.fold(ByteArray(0)) { acc, v -> acc + encodeVarint(v.toLong()) }
    val inner = byteArrayOf(0x0A) + encodeVarint(packed.size.toLong()) + packed
    return byteArrayOf(0x0A) + encodeVarint(inner.size.toLong()) + inner
}

/** Field 5.31's entries as values (res_twca_routes.py lte_resources); 5.32 must count them. */
fun lteResources(raw: ByteArray): List<List<Int>> {
    val entries = protobufFields(field(protobufFields(raw), 5).valueBytes)
    val payloads = entries.filter { it.number == 31 }.map { it.valueBytes }
    if (field(entries, 32).valueVarint != payloads.size.toLong()) throw IllegalArgumentException("field 5.32 does not count field 5.31")
    val values = payloads.map(::resourceValues)
    if (values.zip(payloads).any { (v, payload) -> !encodeResource(v).contentEquals(payload) }) {
        throw IllegalArgumentException("field 5.31 entry does not re-encode to the same bytes")
    }
    return values
}

/**
 * The receive devices and RX PLLs a 5.31 / 5.61 resource holds (res_endc.py resource_receivers), 0xF digits being
 * none. Each digit d of v[0] is a pair of rfm devices, 2(d − 3) and 2(d − 3) + 1 (low digit RX0/RX1, high digit
 * RX2/RX3); each digit p of v[1] is the RX PLL that tunes the pair, p − 3, always 3 + (d − 3) / 2 (devices 0–3 on PLL
 * 0, 4–7 on PLL 1, 8–11 on PLL 2). B3 4RX `[67, 51, …]` (0x43, 0x33) holds devices 0–3 on PLL 0; a 2RX
 * `[243, 243, …]` (0xF3, 0xF3) devices 0/1 on PLL 0. TRM and RF QSH traces on the OnePlus 13 (stock 0542 2026-12-15,
 * 1.2.4 2026-12-16) show those devices and PLLs. One PLL tunes one band: in the stock rows of 137 cards (43 SM8750,
 * 84 SM8850, 10 SM8975), with contiguous NR read through 5.65 / 5.66, no LTE CA (96,125), EN-DC (63,189) or NR-CA
 * (58,530) row puts two bands on one, and a new row may not either. The PLL is not in the sig_paths: on 0542 B1 2RX
 * [148, 19] and B41 2RX [153, 93] are both on PLL 0, on paths that never meet. With rows that broke this, RFCard
 * Studio 1.2.2's build crash-looped the OnePlus 13's modem (2026-12-16): `trm_rf_alloc.cpp:1696: RF alloc returned
 * FALSE for bands: 0x0 0x100 0x5` (B1 + B3 + B41; the build had B1 4RX 67/51 with B41 2RX 243/243, both PLL 0).
 */
fun resourceReceivers(values: List<Int>): Set<Int> {
    val held = HashSet<Int>()
    for (slot in 0..1) {
        val value = values[slot]
        for (digit in intArrayOf(value shr 4, value and 0x0F)) if (digit != 0x0F) held.add(slot shl 8 or digit)
    }
    return held
}

/**
 * Two carriers of one band share an RX PLL only where the row leaves none free. Of the stock rows of an SM8850
 * firmware's 60 cards with two LTE bands and one of them twice, all 4,404 give the two carriers a PLL each; with a third
 * band they share. A OnePlus 15 (0305) whose build had 47 such rows on one PLL crashed within minutes of the write
 * (2026-12-20): `trm_rf_alloc.cpp:2441: RF alloc returned FALSE for bands: 0x0 0x0 0x41` (B1 + B7) and `0x5` (B1 + B3).
 * Without these rows it still crashed on B1 + B7, for B7 at four antennas ([ResourceTranslator.options]); whether they
 * crash a modem by themselves is not known. Rows of a shape (technologies, number of bands) the base card itself shares
 * in are let through, as some cards do with three carriers of one band.
 */
internal class PllSharing {
    private val stock = HashSet<List<Int>>()

    /** A row of the base card: per component its (technology, band) and its resources, one per carrier. */
    fun learn(parts: List<Pair<Pair<Int, Int>, List<List<Int>>>>) {
        if (wastes(parts)) stock.add(shape(parts))
    }

    fun refuses(parts: List<Pair<Pair<Int, Int>, List<List<Int>>>>): Boolean = wastes(parts) && shape(parts) !in stock

    private fun shape(parts: List<Pair<Pair<Int, Int>, List<List<Int>>>>): List<Int> =
        parts.map { it.first.first }.sorted() + parts.distinctBy { it.first }.size

    private fun wastes(parts: List<Pair<Pair<Int, Int>, List<List<Int>>>>): Boolean {
        if (parts.distinctBy { it.first }.size == parts.size) return false
        val plls = parts.map { (_, resources) -> resources.flatMap(::resourceReceivers).filterTo(HashSet()) { it shr 8 == 1 } }
        if (plls.flatten().toSet().size >= PLLS) return false
        return parts.indices.any { i -> (0 until i).any { parts[it].first == parts[i].first && plls[it].any { pll -> pll in plls[i] } } }
    }

    private companion object {
        const val PLLS = 3
    }
}

/** The sig_paths a resource uses, RX then TX (res_twca_routes.py resource_paths). */
fun resourcePaths(values: List<Int>): List<Int> = PATH_SLOTS.filter { slotUsed(values, it) }.map { slotPath(values, it) }

/** (RX paths, TX paths) (res_twca_routes.py resource_shape). */
fun resourceShape(values: List<Int>): Pair<Int, Int> =
    RX_SLOTS.count { slotUsed(values, it) } to TX_SLOTS.count { slotUsed(values, it) }

fun descriptorBand(descriptor: ByteKey): Int = RfDescriptor.band(descriptor.bytes)

/**
 * sig_path → the transceiver LNA inputs (device, port) it uses, from a card's decompressed cmn (res_twca_routes.py
 * lna_ports). Each path's chain ([cmnPathChains]) lists the devices along it, each with type (1), device (2) and port
 * (3); type 13 is the transceiver. On 0542, B3 36 and B7 56 are both transceiver 70 port 8, and no stock row puts two bands on one
 * LNA input.
 */
fun lnaPorts(cmnRaw: ByteArray): Map<Int, Set<Pair<Int, Int>>> {
    val ports = HashMap<Int, Set<Pair<Int, Int>>>()
    for ((path, chain) in cmnPathChains(cmnRaw)) {
        val found = HashSet<Pair<Int, Int>>()
        for (element in protobufFields(chain)) {
            if (element.number != 2) continue
            val values = protobufFields(element.valueBytes).filter { it.wire == 0 }.associate { it.number to it.valueVarint.toInt() }
            if ((values[1] ?: 0) == 13) found.add((values[2] ?: 0) to (values[3] ?: 0))
        }
        ports[path] = found
    }
    return ports
}

/**
 * sig_path → the envelope tracker outputs (device, port) on a transmit path's chain, type 2: one per transmit device
 * ([RfCardEndc.Translator]'s trackers; res_twca_routes.py tracker_ports). Two bands that transmit in one row go
 * through two of them, unless the base card's own rows pair those paths.
 */
fun trackerPorts(cmnRaw: ByteArray): Map<Int, Set<Pair<Int, Int>>> {
    val ports = HashMap<Int, Set<Pair<Int, Int>>>()
    for ((path, chain) in cmnPathChains(cmnRaw)) {
        val found = HashSet<Pair<Int, Int>>()
        for (element in protobufFields(chain)) {
            if (element.number != 2) continue
            val values = protobufFields(element.valueBytes).filter { it.wire == 0 }.associate { it.number to it.valueVarint.toInt() }
            if ((values[1] ?: 0) == 2) found.add((values[2] ?: 0) to (values[3] ?: 0))
        }
        ports[path] = found
    }
    return ports
}

/**
 * The cmn's sig_paths, each with its device chain: cmn field 1 holds the sig_path list (field 31: one entry per path,
 * the number in its first field) and, in the same order, one chain per path. The chains are field 44 up to SM8850 and
 * field 42 on SM8975 (where 43 / 44 became 41 / 42); the one whose count follows the path list is taken.
 */
internal fun cmnPathChains(cmnRaw: ByteArray): List<Pair<Int, ByteArray>> {
    val inner = protobufFields(field(protobufFields(cmnRaw), 1).valueBytes)
    val paths = protobufFields(field(inner, 31).valueBytes).filter { it.number == 2 }.map { entry ->
        protobufFields(entry.valueBytes).firstOrNull()?.valueVarint?.toInt() ?: 0
    }
    val chains = listOf(44, 42).map { number -> inner.filter { it.number == number }.map { it.valueBytes } }
        .firstOrNull { it.size == paths.size }
        ?: throw IllegalArgumentException("cmn field 44 does not follow the sig_path list")
    return paths.zip(chains)
}

/** The decompressed cmn of a card read by [readCard] (res_twca_routes.py card_cmn). */
fun cardCmn(card: CardRes): ByteArray {
    val item = card.parsed.items.firstOrNull { it.path?.endsWith("_cmn.dat") == true }
        ?: throw IllegalArgumentException("no _cmn.dat item in the MBN")
    return RfCardZlib.decompress(requireNotNull(item.data), 6)
}

/** A resource picked for a component: an index into the base 5.31, or the values of a new entry. */
class ResourcePick private constructor(val index: Int?, val values: List<Int>?) {
    companion object {
        fun existing(index: Int) = ResourcePick(index, null)
        fun new(values: List<Int>) = ResourcePick(null, values)
    }
}

/**
 * res_twca_routes.py ResourceTranslator: picks the base card's 5.31 resources for a donor route row.
 *
 * The donor is the same phone family with more receive paths configured; its rows say how the phone pairs bands.
 * Its sig_paths are translated by votes learned from what both cards carry: for every descriptor both cards route,
 * base and donor resources with the same first/tail values and the same used slots are aligned slot by slot. A donor
 * path with no vote has no base counterpart (B7's third and fourth antenna on 0542), and a row using it is dropped.
 * Every base resource of a component's band and shape is a candidate; when none is fully consistent with the votes,
 * a new resource is offered: the top voted paths, each followed by the value the base's own resources put after that
 * path (always 0 on 0542; the donors use 1 and 2), and the donor's first/tail values. The row takes the combination
 * that has the fewest mid/high-band path pairs the base never shows in one row, then the fewest such pairs overall
 * plus vote mismatches, then the most top votes and first/tail matches. Paths of different bands in a row must not
 * repeat, nor share an LNA input of the base card's cmn ([lnaPorts]), and two bands must not hold one receiver
 * ([resourceReceivers]) unless the base's own rows pair those two resources; two carriers of one band hold the same
 * receivers and PLL or none in common, as in every stock row, and not the same while a PLL is free ([PllSharing]). A row
 * is accepted only when every path pair
 * between two bands that are not low bands is one the base card's own rows show together. Separate LNA inputs alone
 * are not enough: on 0542, sig_paths 35 and 150 run through the same devices, yet the stock rows use 150 (147 for B1)
 * only next to a high band (B41), and the donor does the same next to B7. A build that took a B7 + B3 pairing on LNA
 * inputs alone picked 35, and FET's 28A-7A-3A with B28 as PCell crash-looped the modem (trm_rf_alloc.cpp:1696, bands
 * 0x8000044; 2026-12-15 21:44).
 */
class ResourceTranslator(
    private val baseResources: List<List<Int>>,
    private val donorDescriptors: List<ByteKey>,
    private val donorMappings: List<Pair<Int, Int>>,
    private val donorResources: List<List<Int>>,
    baseDescriptors: List<ByteKey>,
    baseMappings: List<Pair<Int, Int>>,
    baseRows: Map<Int, List<List<Int>>>,
    donorRows: Map<Int, List<List<Int>>>,
    private val baseLna: Map<Int, Set<Pair<Int, Int>>>,
    private val baseTrackers: Map<Int, Set<Pair<Int, Int>>> = emptyMap(),
) {
    /** (band, donor path) → base path → votes. */
    private val votes = HashMap<Pair<Int, Int>, HashMap<Int, Int>>()

    /** (band, RX count, TX count) → base resources, ascending. */
    private val candidates = HashMap<Triple<Int, Int, Int>, MutableList<Int>>()

    /** Path pairs (low path, high path) the base routes in one row between two bands. */
    private val stockPairs = HashSet<Long>()

    /** Resource pairs that hold a PLL together on two bands of one base row ([resourceReceivers]); empty on every stock card. */
    private val sharedReceivers = HashSet<Pair<List<Int>, List<Int>>>()

    /** TX path sets of two bands on one tracker output ([trackerPorts]) in a base row. */
    private val sharedTx = HashSet<Pair<Set<Int>, Set<Int>>>()

    private val pllSharing = PllSharing()

    private fun txPaths(values: List<Int>): Set<Int> = TX_SLOTS.filter { slotUsed(values, it) }.mapTo(HashSet()) { slotPath(values, it) }
    private fun outputs(tx: Set<Int>): Set<Pair<Int, Int>> = tx.flatMapTo(HashSet()) { baseTrackers[it].orEmpty() }

    private val cache = HashMap<List<Int>, Translation>()
    private val lowerCache = HashMap<List<Int>, Lowered?>()

    class Translation(val picks: List<ResourcePick>?, val reason: String?)

    init {
        val (baseUse, baseBands) = routeUsage(baseDescriptors, baseMappings, baseRows)
        val (donorUse, _) = routeUsage(donorDescriptors, donorMappings, donorRows)
        for ((descriptor, baseIndexes) in baseUse) {
            val band = descriptorBand(descriptor)
            for (x in donorUse[descriptor].orEmpty()) {
                val dv = donorResources[x]
                for (b in baseIndexes) {
                    val bv = baseResources[b]
                    if (dv.subList(0, 2) != bv.subList(0, 2) || dv.subList(16, 18) != bv.subList(16, 18)) continue
                    if (PATH_SLOTS.any { slotUsed(bv, it) != slotUsed(dv, it) }) continue
                    for (k in PATH_SLOTS) {
                        if (!slotUsed(bv, k)) continue
                        val counter = votes.getOrPut(band to slotPath(dv, k)) { HashMap() }
                        val path = slotPath(bv, k)
                        counter[path] = (counter[path] ?: 0) + 1
                    }
                }
            }
        }
        for (b in baseBands.keys.sorted()) {
            for (band in baseBands.getValue(b).sorted()) {
                val (rx, tx) = resourceShape(baseResources[b])
                candidates.getOrPut(Triple(band, rx, tx)) { mutableListOf() }.add(b)
            }
        }
        for (table in baseRows.values) {
            for (row in table) {
                val parts = row.dropLast(1).map { r ->
                    descriptorBand(baseDescriptors[baseMappings[r].first]) to resourcePaths(baseResources[baseMappings[r].second])
                }
                pllSharing.learn(row.dropLast(1).mapIndexed { i, r -> (RfCardEndc.LTE_TECH to parts[i].first) to listOf(baseResources[baseMappings[r].second]) })
                for (i in parts.indices) for (j in i + 1 until parts.size) {
                    if (parts[i].first == parts[j].first) continue
                    for (p in parts[i].second) for (q in parts[j].second) stockPairs.add(pairKey(p, q))
                    val a = baseResources[baseMappings[row[i]].second]
                    val b = baseResources[baseMappings[row[j]].second]
                    if (resourceReceivers(a).any { it in resourceReceivers(b) }) {
                        sharedReceivers.add(a to b)
                        sharedReceivers.add(b to a)
                    }
                    val ta = txPaths(a)
                    val tb = txPaths(b)
                    if (outputs(ta).any { it in outputs(tb) }) {
                        sharedTx.add(ta to tb)
                        sharedTx.add(tb to ta)
                    }
                }
            }
        }
    }

    private inner class Option(val score: Int, val mismatches: Int, val pick: ResourcePick, val values: List<Int>) {
        val paths: List<Int> = resourcePaths(values)
        val inputs: Set<Pair<Int, Int>> = paths.flatMapTo(HashSet()) { baseLna[it].orEmpty() }
        val receivers: Set<Int> = resourceReceivers(values)
        val tx: Set<Int> = txPaths(values)
        val trackers: Set<Pair<Int, Int>> = outputs(tx)

        /** Whether this and [other], on two bands of one row, transmit through one tracker output as no base row does. */
        fun sharesTxWith(other: Option): Boolean =
            trackers.any { it in other.trackers } && (tx to other.tx) !in sharedTx

        /** Whether this and [other], on two bands of one row, hold a receiver the base card never gives two bands. */
        fun sharesReceiverWith(other: Option): Boolean =
            receivers.any { it in other.receivers } && (values to other.values) !in sharedReceivers
    }

    private fun options(band: Int, dv: List<Int>): Pair<List<Option>?, String?> {
        val slots = PATH_SLOTS.filter { slotUsed(dv, it) }
        for (k in slots) if (votes[band to slotPath(dv, k)] == null) return null to "B$band sig_path ${slotPath(dv, k)} has no base counterpart"
        val tops = slots.associateWith { topPath(votes.getValue(band to slotPath(dv, it))) }
        val (rx, tx) = resourceShape(dv)
        val result = ArrayList<Option>()
        for (b in candidates[Triple(band, rx, tx)].orEmpty()) {
            val bv = baseResources[b]
            val mismatches = slots.count { slotPath(bv, it) !in votes.getValue(band to slotPath(dv, it)) }
            val score = slots.count { slotPath(bv, it) == tops.getValue(it) } +
                (if (bv.subList(0, 2) == dv.subList(0, 2)) 2 else 0) + (if (bv.subList(16, 18) == dv.subList(16, 18)) 1 else 0)
            result.add(Option(score, mismatches, ResourcePick.existing(b), bv))
        }
        if (result.none { it.mismatches == 0 }) {
            val values = dv.toMutableList()
            for (k in slots) setSlotPath(values, k, tops.getValue(k))
            // The votes can put two of the base's 2RX sets into one 4RX resource. On 0305 B7's 291, 301 and 661, 663 are
            // the same two LNA inputs, so that is two antennas named twice: 192 rows of a build had it, none of the
            // card's own, and the modem crashed on B1 + B7 until they were gone (2026-12-20, trm_rf_alloc.cpp:2441).
            val inputs = RX_SLOTS.filter { slotUsed(values, it) }.flatMap { baseLna[slotPath(values, it)].orEmpty() }
            if (inputs.size == inputs.toSet().size) result.add(Option(-1, 0, ResourcePick.new(values), values))
        }
        return result to null
    }

    /** (band, donor resource values) per component of a donor row (terminator included in [donorRow]). */
    private fun components(donorRow: List<Int>): List<Pair<Int, List<Int>>> = donorRow.dropLast(1).map { routeId ->
        val (a, b) = donorMappings[routeId]
        descriptorBand(donorDescriptors[a]) to donorResources[b]
    }

    /**
     * The best combination of one option per component, with its rank, or null when every one repeats a sig_path
     * or an LNA input between two bands (res_twca_routes.py ResourceTranslator.search). itertools.product order:
     * the last component varies fastest; a later combination wins only when strictly better.
     */
    private fun search(bands: List<Int>, options: List<List<Option>>): Pair<IntArray, List<Option>>? {
        val n = options.size
        // The most score the components from depth d on can still add.
        val maxScore = IntArray(n + 1)
        for (d in n - 1 downTo 0) maxScore[d] = maxScore[d + 1] + (options[d].maxOfOrNull { it.score } ?: 0)
        var bestRank: IntArray? = null
        var best: List<Option>? = null
        val chosen = arrayOfNulls<Option>(n)
        // Depth first in the same order as itertools.product. A pick that clashes with an earlier one is not followed:
        // every combination below it would be refused. Unseen pairs and mismatches only grow with depth, so when even
        // the best a branch could still reach is not strictly better than the best so far, nothing below it can win
        // either (a later combination wins only when strictly better). The result is the full search's, faster.
        fun visit(depth: Int, unseenMid: Int, unseen: Int, mismatches: Int, score: Int) {
            if (depth == n) {
                if (pllSharing.refuses(bands.indices.map { (RfCardEndc.LTE_TECH to bands[it]) to listOf(chosen[it]!!.values) })) return
                val rank = intArrayOf(-unseenMid, -(unseen + mismatches), score)
                if (bestRank == null || compareRanks(rank, bestRank!!) > 0) {
                    bestRank = rank
                    best = chosen.map { it!! }
                }
                return
            }
            for (option in options[depth]) {
                var addMid = 0
                var add = 0
                var clash = false
                for (i in 0 until depth) {
                    val left = chosen[i]!!
                    if (bands[i] == bands[depth]) {
                        // Two carriers of one band: the same receivers and PLL, or none in common (every stock row).
                        if (left.receivers != option.receivers && left.receivers.any { it in option.receivers }) {
                            clash = true
                            break
                        }
                        continue
                    }
                    if (left.paths.any { it in option.paths } || left.inputs.any { it in option.inputs } || left.sharesReceiverWith(option) ||
                        left.sharesTxWith(option)
                    ) {
                        clash = true
                        break
                    }
                    var count = 0
                    for (p in left.paths) for (q in option.paths) if (pairKey(p, q) !in stockPairs) count++
                    add += count
                    if (bands[i] !in LOW_BANDS && bands[depth] !in LOW_BANDS) addMid += count
                }
                if (clash) continue
                val mid = unseenMid + addMid
                val all = unseen + add
                val mis = mismatches + option.mismatches
                val sc = score + option.score
                val bound = bestRank
                if (bound != null && compareRanks(intArrayOf(-mid, -(all + mis), sc + maxScore[depth + 1]), bound) <= 0) continue
                chosen[depth] = option
                visit(depth + 1, mid, all, mis, sc)
            }
        }
        visit(0, 0, 0, 0, 0)
        return bestRank?.let { it to best!! }
    }

    /** The picks for each component of [donorRow] (terminator included), or why the row cannot be expressed. */
    fun translate(donorRow: List<Int>): Translation = cache.getOrPut(donorRow) {
        val bands = ArrayList<Int>()
        val options = ArrayList<List<Option>>()
        for ((band, dv) in components(donorRow)) {
            val (choices, reason) = options(band, dv)
            if (choices == null) return@getOrPut Translation(null, reason)
            bands.add(band)
            options.add(choices)
        }
        val found = search(bands, options)
        when {
            found == null -> Translation(null, "every choice repeats a sig_path, an LNA input or a receiver between two bands")
            found.first[0] < 0 -> Translation(null, "${-found.first[0]} mid/high-band sig_path pairs the base card never routes together")
            else -> Translation(found.second.map { it.pick }, null)
        }
    }

    /** A row taken with some of its 4RX components at 2RX: the picks and the indexes of the lowered components. */
    class Lowered(val picks: List<ResourcePick>, val components: List<Int>)

    /**
     * A donor row the base cannot route, with some 4RX components taken at 2RX, or null (res_twca_routes.py
     * ResourceTranslator.lower). On 0542 a band on the first antenna pins its switch (cmn device 61 port 10: B1/B3
     * state 00, or 03 next to B41; B7 0b), so B7 leaves B1/B3 their third and fourth antenna only, and B7 itself has
     * two. The donor cards have no sub-variant that small, so one is made: the fewest mid/high-band components are
     * lowered (the first such set in order) so that the row passes the same checks as any other. A lowered component
     * takes any of the base's own 2RX resources of its band with the same number of TX paths.
     */
    fun lower(donorRow: List<Int>): Lowered? = lowerCache.getOrPut(donorRow) { lowerUncached(donorRow) }

    private fun lowerUncached(donorRow: List<Int>): Lowered? {
        val components = components(donorRow)
        val bands = components.map { it.first }
        val four = components.indices.filter { components[it].first !in LOW_BANDS && resourceShape(components[it].second).first == 4 }
        for (count in 1..four.size) {
            for (lowered in combinations(four, count)) {
                val options = ArrayList<List<Option>>()
                for ((i, component) in components.withIndex()) {
                    val (band, dv) = component
                    val choices = if (i in lowered) {
                        candidates[Triple(band, 2, resourceShape(dv).second)].orEmpty()
                            .map { Option(0, 0, ResourcePick.existing(it), baseResources[it]) }
                    } else {
                        options(band, dv).first.orEmpty()
                    }
                    if (choices.isEmpty()) break
                    options.add(choices)
                }
                if (options.size != components.size) continue
                val found = search(bands, options) ?: continue
                if (found.first[0] == 0) return Lowered(found.second.map { it.pick }, lowered)
            }
        }
        return null
    }

    companion object {
        private fun pairKey(p: Int, q: Int): Long = if (p <= q) (p.toLong() shl 32) or q.toLong() else (q.toLong() shl 32) or p.toLong()

        /** itertools.combinations(items, count): index tuples in lexicographic order. */
        internal fun combinations(items: List<Int>, count: Int): List<List<Int>> {
            if (count == 0) return listOf(emptyList())
            if (items.size < count) return emptyList()
            return combinations(items.drop(1), count - 1).map { listOf(items[0]) + it } + combinations(items.drop(1), count)
        }

        private fun compareRanks(a: IntArray, b: IntArray): Int {
            for (i in a.indices) if (a[i] != b[i]) return a[i].compareTo(b[i])
            return 0
        }

        /** The most voted path; the lower path number on a tie (res_twca_routes.py top_path). */
        internal fun topPath(counter: Map<Int, Int>): Int =
            counter.entries.minWith(compareBy<Map.Entry<Int, Int>>({ -it.value }, { it.key })).key

        /** Descriptor → resources it maps to in the route rows; resource → bands using it (res_twca_routes.py route_usage). */
        internal fun routeUsage(
            descriptors: List<ByteKey>,
            mappings: List<Pair<Int, Int>>,
            rows: Map<Int, List<List<Int>>>,
        ): Pair<Map<ByteKey, Set<Int>>, Map<Int, Set<Int>>> {
            val byDescriptor = HashMap<ByteKey, MutableSet<Int>>()
            val bands = HashMap<Int, MutableSet<Int>>()
            for (table in rows.values) for (row in table) for (routeId in row.dropLast(1)) {
                val (a, b) = mappings[routeId]
                byDescriptor.getOrPut(descriptors[a]) { HashSet() }.add(b)
                bands.getOrPut(b) { HashSet() }.add(descriptorBand(descriptors[a]))
            }
            return byDescriptor to bands
        }
    }
}
