package im.hiroki.rfcardstudio.rfcard

import im.hiroki.rfcardstudio.rfcard.RfCardEndc.Card
import im.hiroki.rfcardstudio.rfcard.RfCardEndc.Comp
import im.hiroki.rfcardstudio.rfcard.RfCardEndc.bandwidthTotal
import im.hiroki.rfcardstudio.rfcard.RfCardEndc.bgGet
import im.hiroki.rfcardstudio.rfcard.RfCardEndc.bgSet
import im.hiroki.rfcardstudio.rfcard.RfCardEndc.maxLayers

/**
 * Adds NR-CA (SA carrier aggregation) combos to an RF card's RES, each route translated from a donor card. Ported from
 * qcom-rfcard-efs-override (GPL-3.0) tools/res_nrca.py add_nrca; the output is byte for byte the same.
 *
 * RES field 5 keeps the NR-CA route tables next to the LTE and EN-DC ones: field 68 / 70 / 72 / 74 / 76 for 1–5
 * components, a contiguous component (n78C, n78D, n41C) being one component whose resources are a 5.65 / 5.66 list.
 * The RRC side is 7.4 / 7.8 / 7.11 / 7.12 / 7.13 on the 7.1 band groups EN-DC uses too.
 *
 * Rows are not matched to records one to one. A row's first component is the PCell and carries the UL flag; then come
 * SCells that can carry UL, then receive-only SCells; a row's bandwidths and layers are upper limits. A record is
 * served by a row ([rowServes]) when the row's first component is the record's PCell band group and each band group
 * finds a component of its band and DL class with at least its DL bandwidth and layers (and UL with at least its UL
 * bandwidth when it carries UL). Rows are sorted by the band of each component in row order, and every stock record
 * of 137 cards, for every band group with UL as PCell, is served at the search key PCell, UL SCells by band, DL SCells
 * by band ([searchKey]), but for 38 SUL records (no route at all) and two of the OnePlus 16. So the modem looks a
 * configuration up by that key and takes the first row of the run that serves it ([foundRow]).
 *
 * A donor record the base lacks goes in when, for every band group with UL as PCell, the donor has a serving row (one
 * record of OnePlus 16 card 0660, N1A + N78C with UL on both, has none with n1 as PCell, and is left out) and the first
 * such row of the donor's run translates to the base card's resources and passes the base's checks
 * ([RfCardEndc.Translator]: receivers and RX PLLs, receive chains, LNA inputs, antenna switch states, stock path pairs,
 * two carriers of one band on the same receivers and PLL or none in common, contiguous carriers apart). The row goes
 * at the end of its run, after the base's own rows; a row with descriptors the base table holds is not added again.
 */
object RfCardNrca {

    private val NRCA_TABLE_FOR_COMPONENTS: Map<Int, Int> = mapOf(1 to 68, 2 to 70, 3 to 72, 4 to 74, 5 to 76)
    const val NO_NRCA = "the base card has no NR-CA combos"
    const val NO_DONOR_NRCA = "the donor card has no NR-CA combos"

    /** res_nrca.py has_nrca: whether a RES has an NR-CA table (RRC field 7.8). */
    fun hasNrca(raw: ByteArray): Boolean = protobufFields(field(protobufFields(raw), 7).valueBytes).any { it.number == 8 }

    /** res_nrca.py nrca_count: the NR-CA records of a RES, 0 for a card without an NR-CA table. */
    fun nrcaCount(raw: ByteArray): Int =
        protobufFields(field(protobufFields(raw), 7).valueBytes).firstOrNull { it.number == 8 }?.valueVarint?.toInt() ?: 0

    /** The name ([nrcaName]) of every NR-CA record of a decompressed res, in order; empty for a card without NR-CA. */
    fun recordNames(raw: ByteArray): List<String> {
        if (!hasNrca(raw)) return emptyList()
        val rrc = RfCardEndc.Rrc(field(protobufFields(raw), 7).valueBytes, RfCardEndc.NRCA_RRC)
        return rrc.refs.indices.map { nrcaName(rrc.record(it).first) }
    }

    /**
     * The power class of an NR-CA record (res_nrca.py power_class): the low three bits of byte 0 of its properties.
     * 2 or 3 on every record of the OnePlus 13's and 15's cards (2 where a TDD band carries the uplink). 6 is on the
     * POCO F8 Ultra's alone: always two uplink layers on n41 / n77 / n78, and no band with a TX of its own that meets
     * it (num_tx_meeting_combo_pc 0), which reads as power class 1.5, two transmitters added up.
     */
    fun powerClass(prop: ByteKey): Int = prop.bytes[0].toInt() and 7

    /** The power classes ([powerClass]) the NR-CA records of a decompressed res give; empty for a card without NR-CA. */
    fun powerClasses(raw: ByteArray): Set<Int> {
        if (!hasNrca(raw)) return emptySet()
        val rrc = RfCardEndc.Rrc(field(protobufFields(raw), 7).valueBytes, RfCardEndc.NRCA_RRC)
        return rrc.refs.indices.mapTo(HashSet()) { powerClass(rrc.record(it).second) }
    }

    /** The sort key of a route row: the band of each component, in row order (res_nrca.py row_band_key). */
    internal fun rowBandKey(row: List<Int>, descriptors: List<ByteKey>, mappings: List<Pair<Int, Int>>): List<Int> =
        row.dropLast(1).map { RfDescriptor.band(descriptors[mappings[it].first].bytes) }

    private fun ulClass(d: ByteArray): Int = if (RfDescriptor.isKi(d)) d[8].toInt() and 0x1F else d[10].toInt() and 0xFF

    private fun canCarryUl(d: ByteArray): Boolean = RfDescriptor.hasUl(d) || ulClass(d) != 0

    /** Whether route component [d] can carry band group [bg] (res_nrca.py bg_fits). */
    private fun bgFits(bg: ByteKey, d: ByteKey): Boolean {
        val x = d.bytes
        if (RfDescriptor.tech(x) != RfCardEndc.NR_TECH || RfDescriptor.band(x) != bgGet(bg, "band")) return false
        if (RfDescriptor.dlClass(x) != bgGet(bg, "dl_bw_class")) return false
        if (RfDescriptor.dlBandwidth(x) < bandwidthTotal(bgGet(bg, "dl_bw_per_cc"))) return false
        if (RfDescriptor.rxLayers(x) < maxLayers(bgGet(bg, "dl_ant"))) return false
        if (bgGet(bg, "ul_bw_class") != 0) {
            if (!canCarryUl(x) || RfDescriptor.ulBandwidth(x) < bandwidthTotal(bgGet(bg, "ul_bw_per_cc"))) return false
        }
        return true
    }

    /** Whether a row (its component descriptors) serves the record [bgs] with band group [pcell] as PCell. */
    internal fun rowServes(bgs: List<ByteKey>, pcell: Int, descriptors: List<ByteKey>): Boolean {
        if (descriptors.size != bgs.size || !RfDescriptor.hasUl(descriptors[0].bytes) || !bgFits(bgs[pcell], descriptors[0])) return false
        val rest = bgs.filterIndexed { i, _ -> i != pcell }
        return permutations((1 until descriptors.size).toList()).any { order -> rest.indices.all { bgFits(rest[it], descriptors[order[it]]) } }
    }

    private fun permutations(items: List<Int>): Sequence<List<Int>> = sequence {
        if (items.size <= 1) {
            yield(items)
            return@sequence
        }
        for (i in items.indices) {
            val rest = items.filterIndexed { j, _ -> j != i }
            for (tail in permutations(rest)) yield(listOf(items[i]) + tail)
        }
    }

    /** The band order the modem looks the record up by with [pcell] as PCell (res_nrca.py search_key). */
    internal fun searchKey(bgs: List<ByteKey>, pcell: Int): List<Int> {
        val rest = bgs.filterIndexed { i, _ -> i != pcell }
        val ul = rest.filter { bgGet(it, "ul_bw_class") != 0 }.map { bgGet(it, "band") }.sorted()
        val dl = rest.filter { bgGet(it, "ul_bw_class") == 0 }.map { bgGet(it, "band") }.sorted()
        return listOf(bgGet(bgs[pcell], "band")) + ul + dl
    }

    private fun comparable(bg: ByteKey): ByteKey = bgSet(bgSet(bg, "ul_qam_cap_index", 0), "num_tx_meeting_combo_pc", 0)

    private val BYTES_ORDER = Comparator<ByteKey> { a, b ->
        val x = a.bytes
        val y = b.bytes
        for (i in 0 until minOf(x.size, y.size)) {
            val c = (x[i].toInt() and 0xFF) - (y[i].toInt() and 0xFF)
            if (c != 0) return@Comparator c
        }
        x.size - y.size
    }

    /** What tells two NR-CA records apart across cards (res_nrca.py record_key). */
    private fun recordKey(bgs: List<ByteKey>, prop: ByteKey): Pair<List<ByteKey>, ByteKey> =
        bgs.map(::comparable).sortedWith(BYTES_ORDER) to ByteKey(prop.bytes.copyOfRange(0, 4))

    /** "n78C-n1A": the bands of a record with their DL class, highest band first (res_nrca.py nrca_name). */
    fun nrcaName(bgs: List<ByteKey>): String = bgs
        .sortedWith(compareBy({ -bgGet(it, "band") }, { -bgGet(it, "dl_bw_class") }))
        .joinToString("-") { bg ->
            val cls = bgGet(bg, "dl_bw_class")
            "n${bgGet(bg, "band")}${if (cls != 0) (64 + cls).toChar() else '_'}"
        }

    /** The base NR-CA record a new one takes its card-specific property indexes from (res_nrca.py reference_property). */
    private fun referenceProperty(newBgs: List<ByteKey>, records: List<Pair<List<ByteKey>, ByteKey>>): ByteKey {
        fun bands(bgs: List<ByteKey>) = bgs.map { bgGet(it, "band") }.sorted()
        fun uls(bgs: List<ByteKey>) = bgs.filter { bgGet(it, "ul_bw_class") != 0 }.map { bgGet(it, "band") }.sorted()
        fun classes(bgs: List<ByteKey>) = bgs.map { bgGet(it, "dl_bw_class") }.sorted()
        val b = bands(newBgs)
        val u = uls(newBgs)
        val c = classes(newBgs)
        var best: Pair<Pair<Int, Int>, ByteKey>? = null
        for ((bgs, prop) in records) {
            val rb = bands(bgs)
            val score = (8 * (if (rb == b) 1 else 0) + 4 * (if (bgs.size == newBgs.size) 1 else 0) + 2 * (if (uls(bgs) == u) 1 else 0) +
                (if (classes(bgs) == c) 1 else 0)) to b.toSet().intersect(rb.toSet()).size
            if (best == null || score.first > best.first.first || (score.first == best.first.first && score.second > best.first.second)) {
                best = score to prop
            }
        }
        return best!!.second
    }

    /** The row the modem's search finds for [bgs] with [pcell] as PCell, or null (res_nrca.py found_row). */
    internal fun foundRow(table: List<List<Int>>, descriptors: List<ByteKey>, mappings: List<Pair<Int, Int>>, bgs: List<ByteKey>, pcell: Int): Int? {
        val keys = table.map { rowBandKey(it, descriptors, mappings) }
        val key = searchKey(bgs, pcell)
        var position = RfCardEndc.lowerBound(keys, key)
        while (position < keys.size && keys[position] == key) {
            if (rowServes(bgs, pcell, table[position].dropLast(1).map { descriptors[mappings[it].first] })) return position
            position++
        }
        return null
    }

    class Row(val pcellBand: Int, val donorRow: Int, val finalRow: Int, val routeStatus: String)

    class Variant(
        val donorRecordIndex: Int,
        val rrcExpression: String,
        val field: Int,
        val rows: List<Row>,
        /** The donor it came from in a merged build ([mergeSummaries]); empty otherwise. */
        val donorCard: String = "",
    )

    /** res_nrca.py add_nrca's report. */
    class Summary(
        val nrcaBefore: Int,
        val nrcaAdded: Int,
        val nrcaAfter: Int,
        val targets: Map<String, List<Variant>>,
        val dropped: List<RfCardEndc.Dropped>,
        val routeRowsAppended: Map<Int, Int> = emptyMap(),
        val bandGroupsBefore: Int = 0,
        val bandGroupsAfter: Int = 0,
        val propertiesBefore: Int = 0,
        val propertiesAfter: Int = 0,
        val nrResourcesBefore: Int = 0,
        val nrResourcesAfter: Int = 0,
        val contiguousListsBefore: Int = 0,
        val contiguousListsAfter: Int = 0,
        val descriptorsAfter: Int = 0,
        val mappingsAfter: Int = 0,
        val addedByDonor: Map<String, Int> = emptyMap(),
        val skippedDonors: Map<String, String> = emptyMap(),
    )

    /** [add]'s reports of several donors, in the order they ran, as one (res_nrca.py merge_nrca_reports). */
    fun mergeSummaries(reports: List<Pair<String, Summary>>, skipped: Map<String, String> = emptyMap(), nrcaBefore: Int = 0): Summary {
        if (reports.isEmpty()) return Summary(nrcaBefore, 0, nrcaBefore, emptyMap(), emptyList(), skippedDonors = skipped)
        val first = reports.first().second
        val last = reports.lastOrNull { it.second.nrcaAdded > 0 }?.second ?: first
        val targets = LinkedHashMap<String, MutableList<Variant>>()
        val rows = java.util.TreeMap<Int, Int>()
        for ((card, report) in reports) {
            for ((target, variants) in report.targets) {
                targets.getOrPut(target) { mutableListOf() }.addAll(
                    variants.map { Variant(it.donorRecordIndex, it.rrcExpression, it.field, it.rows, card) },
                )
            }
            report.routeRowsAppended.forEach { (number, count) -> rows[number] = (rows[number] ?: 0) + count }
        }
        val built = targets.values.flatten().map { it.rrcExpression }.toSet()
        return Summary(
            nrcaBefore = first.nrcaBefore,
            nrcaAdded = reports.sumOf { it.second.nrcaAdded },
            nrcaAfter = last.nrcaAfter,
            targets = targets,
            dropped = reports.flatMap { it.second.dropped }.filter { it.expression !in built }.distinctBy { it.expression },
            routeRowsAppended = rows,
            bandGroupsBefore = first.bandGroupsBefore,
            bandGroupsAfter = last.bandGroupsAfter,
            propertiesBefore = first.propertiesBefore,
            propertiesAfter = last.propertiesAfter,
            nrResourcesBefore = first.nrResourcesBefore,
            nrResourcesAfter = last.nrResourcesAfter,
            contiguousListsBefore = first.contiguousListsBefore,
            contiguousListsAfter = last.contiguousListsAfter,
            descriptorsAfter = last.descriptorsAfter,
            mappingsAfter = last.mappingsAfter,
            addedByDonor = reports.associateTo(LinkedHashMap()) { it.first to it.second.nrcaAdded },
            skippedDonors = skipped,
        )
    }

    private class Need(val pcell: Int, val descriptors: List<ByteKey>, val resources: List<List<List<Int>>>, val terminator: Int, val donorRow: Int) {
        var status = ""
        var row: List<Int>? = null
        var finalRow = -1
    }

    private class Planned(
        val target: String,
        val donorRecordIndex: Int,
        val expression: String,
        val field: Int,
        val bgs: List<ByteKey>,
        val prop: ByteKey,
        val needs: List<Need>,
    ) {
        var newBgs: List<ByteKey> = emptyList()
    }

    /** (field, band key) → the rows of an NR-CA table with that key, in order, with their index and descriptors. */
    private fun runsOf(card: Card): Map<Pair<Int, List<Int>>, List<Triple<Int, List<Int>, List<ByteKey>>>> {
        val runs = HashMap<Pair<Int, List<Int>>, MutableList<Triple<Int, List<Int>, List<ByteKey>>>>()
        for (number in RfCardEndc.NRCA_FIELDS) {
            for ((i, row) in (card.rows[number] ?: emptyList()).withIndex()) {
                val ds = row.dropLast(1).map { card.descriptors[card.mappings[it].first] }
                runs.getOrPut(number to ds.map { RfDescriptor.band(it.bytes) }) { mutableListOf() }.add(Triple(i, row, ds))
            }
        }
        return runs
    }

    /**
     * The RES [raw] (the base card, possibly with LTE and EN-DC combos added) with the donor's NR-CA combos of
     * [nrBands] (null: every band) the base lacks; with [ulCa] false, records with more than one UL band group are left
     * out. [stockRaw] is the base card as shipped. With [ownPowerClasses], a donor record of a power class
     * ([powerClass]) not among them is left out: the generator gives the ones the phone's own cards came to before a
     * card of another phone ([RfCardGenerator.generate]'s fiveGOnly). The routes of such a record are translated to the
     * phone's paths; what it says of transmit power is the other phone's amplifiers. Throws [IllegalArgumentException]
     * on a card it cannot read ([NO_NRCA] / [NO_DONOR_NRCA] when either has no NR-CA table) and
     * [IllegalStateException] when its own checks fail.
     */
    fun add(
        raw: ByteArray,
        stockRaw: ByteArray,
        donorRaw: ByteArray,
        cmnRaw: ByteArray,
        nrBands: List<Int>? = RfCardEndc.DEFAULT_NR_BANDS,
        ulCa: Boolean = true,
        translators: RfCardEndc.Translators? = null,
        donorCard: String = "",
        ownPowerClasses: Set<Int>? = null,
    ): Pair<ByteArray, Summary> {
        if (!hasNrca(raw)) throw IllegalArgumentException(NO_NRCA)
        if (!hasNrca(donorRaw)) throw IllegalArgumentException(NO_DONOR_NRCA)
        val card = Card(raw)
        val stock = Card(stockRaw)
        val donor = Card(donorRaw)
        if (donor.descriptors[0].bytes.size != card.descriptors[0].bytes.size) {
            throw IllegalArgumentException("the donor's route descriptors are not in the base card's layout")
        }
        val rrcRaw = field(protobufFields(raw), 7).valueBytes
        val rrc = RfCardEndc.Rrc(rrcRaw, RfCardEndc.NRCA_RRC)
        val donorRrc = RfCardEndc.Rrc(field(protobufFields(donorRaw), 7).valueBytes, RfCardEndc.NRCA_RRC)
        val stockRrc = RfCardEndc.Rrc(field(protobufFields(stockRaw), 7).valueBytes, RfCardEndc.NRCA_RRC)
        val translator = if (translators == null || donorCard.isEmpty()) RfCardEndc.Translator(stock, donor, cmnRaw)
        else translators.byDonor.getOrPut(donorCard) { RfCardEndc.Translator(stock, donor, cmnRaw) } as RfCardEndc.Translator
        val ki = RfDescriptor.isKi(card.descriptors[0].bytes)

        val baseRecords = rrc.refs.indices.map { rrc.record(it) }
        val stockRecords = stockRrc.refs.indices.map { stockRrc.record(it) }
        val taken = baseRecords.map { recordKey(it.first, it.second) }.toHashSet()
        val donorRuns = runsOf(donor)

        val planned = ArrayList<Planned>()
        val dropped = ArrayList<RfCardEndc.Dropped>()
        for (k in donorRrc.refs.indices) {
            val (bgs, prop) = donorRrc.record(k)
            if (bgs.any { bgGet(it, "tech") != 2 }) continue
            if (nrBands != null && !bgs.all { bgGet(it, "band") in nrBands }) continue
            val uls = bgs.indices.filter { bgGet(bgs[it], "ul_bw_class") != 0 }
            if (!ulCa && uls.size > 1) continue
            val key = recordKey(bgs, prop)
            if (key in taken) continue
            val name = nrcaName(bgs)
            val expression = RfCardEndc.recordExpression(bgs)
            fun drop(reason: String) = dropped.add(RfCardEndc.Dropped(name, k, expression, reason))
            if (ownPowerClasses != null && powerClass(prop) !in ownPowerClasses) {
                drop("power class ${powerClass(prop)}, which none of the phone's own cards gives")
                continue
            }
            if (bgs.any { bgGet(it, "dl_bw_class") == 0 }) {
                drop("a band group has no DL (SUL)")
                continue
            }
            val classReason = bgs.firstNotNullOfOrNull { RfCardEndc.nrClassReason(it, ki) }
            if (classReason != null) {
                drop(classReason)
                continue
            }
            if (prop.bytes[10].toInt() != 0 || prop.bytes[11].toInt() != 0) {
                drop("the record names a SUL RX/TX bitmap")
                continue
            }
            val number = NRCA_TABLE_FOR_COMPONENTS[bgs.size]
            if (number == null) {
                drop("${bgs.size} components")
                continue
            }
            val hits = uls.mapNotNull { pcell ->
                donorRuns[number to searchKey(bgs, pcell)]?.firstOrNull { rowServes(bgs, pcell, it.third) }?.let { pcell to it }
            }
            if (hits.size != uls.size) {
                drop("no donor route row serves it")
                continue
            }
            val needs = ArrayList<Need>()
            var why: String? = null
            for ((pcell, hit) in hits) {
                val (index, row, ds) = hit
                val (resources, _, reason) = translator.planRow(listOf(number, index), donor.components(row), false)
                if (resources == null) {
                    why = reason
                    break
                }
                needs.add(Need(pcell, ds, resources, row.last(), donor.rows.getValue(number).indexOf(row)))
            }
            if (why != null) {
                drop(why)
                continue
            }
            taken.add(key)
            planned.add(Planned(name, k, expression, number, bgs, prop, needs))
        }

        if (planned.isEmpty()) return raw to Summary(rrc.refs.size, 0, rrc.refs.size, emptyMap(), dropped)

        // Route side.
        for (number in RfCardEndc.NRCA_FIELDS) {
            val table = card.rows[number] ?: emptyList()
            check(RfCardEndc.inOrder(table.map { rowBandKey(it, card.descriptors, card.mappings) })) {
                "base NR-CA field $number is not in band order; cannot insert rows into it"
            }
        }
        val builder = RfCardEndc.RouteBuilder(card)
        val held = HashMap<Int, HashSet<List<ByteKey>>>()
        for (number in RfCardEndc.NRCA_FIELDS) {
            val table = card.rows[number] ?: continue
            held[number] = table.map { row -> row.dropLast(1).map { card.descriptors[card.mappings[it].first] } }.toHashSet()
        }
        val addedRows = ArrayList<Pair<Int, Need>>()
        for (plan in planned) {
            for (need in plan.needs) {
                val set = held.getOrPut(plan.field) { HashSet() }
                if (need.descriptors in set) {
                    need.status = "existing"
                    continue
                }
                need.row = builder.addRow(plan.field, need.descriptors, need.resources, need.terminator, ::rowBandKey)
                need.status = "added"
                set.add(need.descriptors)
                addedRows.add(plan.field to need)
            }
        }
        val newField6 = builder.field6()
        val field5 = builder.field5(listOf(RfCardEndc.NRCA_FIELDS, RfCardEndc.ENDC_FIELDS, RfCardEndc.LTE_FIELDS))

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
        val baseBgs = HashMap<Pair<Int, Int>, MutableList<ByteKey>>()
        bgList.take(rrc.bgCount).forEach { baseBgs.getOrPut(bgGet(it, "tech") to bgGet(it, "band")) { mutableListOf() }.add(it) }
        for (plan in planned) {
            val newBgs = plan.bgs.map { original ->
                var bg = original
                val same = baseBgs[bgGet(bg, "tech") to bgGet(bg, "band")].orEmpty()
                val pick = same.filter { (bgGet(it, "ul_bw_class") > 0) == (bgGet(bg, "ul_bw_class") > 0) }.ifEmpty { same }
                if (pick.isNotEmpty()) {
                    bg = bgSet(bg, "ul_qam_cap_index", bgGet(pick[0], "ul_qam_cap_index"))
                    bg = bgSet(bg, "num_tx_meeting_combo_pc", bgGet(pick[0], "num_tx_meeting_combo_pc"))
                }
                bg
            }
            plan.newBgs = newBgs
            val ids = newBgs.map { indexOf(bgList, bgLookup, it) }
            val ref = referenceProperty(plan.bgs, stockRecords).bytes
            val prop = ByteKey(plan.prop.bytes.copyOfRange(0, 4) + ref.copyOfRange(4, 10) + plan.prop.bytes.copyOfRange(10, 12))
            val propIndex = indexOf(props, propLookup, prop)
            val segment = segments.getOrPut(ids.size) { mutableListOf() }
            segment.add(ids)
            refs.add(segment.size - 1 to propIndex)
        }
        val (index, offsets) = rrc.encodeSegments(segments)
        val (fRefs, fCount, fIndex, fOffsets, fProps) = RfCardEndc.NRCA_RRC
        val newRrc = replaceFields(
            rrcRaw,
            mapOf(
                1 to concat(bgList.map { it.bytes }),
                fRefs to concat(refs.map { (a, b) -> u16Row(listOf(a, b)) }),
                fCount to refs.size.toLong(),
                fIndex to u16Row(index),
                fOffsets to concat(offsets.map { encodeVarint(it.toLong()) }),
                fProps to concat(props.map { it.bytes }),
            ),
        )
        val newRaw = replaceFields(raw, mapOf(5 to field5, 6 to newField6, 7 to newRrc))

        // res_nrca.py add_nrca's validation, check for check.
        val checkCard = Card(newRaw)
        val checkRrc = RfCardEndc.Rrc(newRrc, RfCardEndc.NRCA_RRC)
        builder.checkOriginal(checkCard)
        for (number in RfCardEndc.LTE_FIELDS + RfCardEndc.ENDC_FIELDS) check(checkCard.rows[number] == card.rows[number]) { "route field $number changed" }
        for (number in RfCardEndc.NRCA_FIELDS) {
            val table = checkCard.rows[number] ?: emptyList()
            check(RfCardEndc.inOrder(table.map { rowBandKey(it, checkCard.descriptors, checkCard.mappings) })) { "NR-CA field $number is out of band order" }
            val counts = HashMap<List<ByteKey>, Int>()
            for (row in table) {
                val ds = row.dropLast(1).map { checkCard.descriptors[checkCard.mappings[it].first] }
                counts[ds] = (counts[ds] ?: 0) + 1
            }
            for ((n, need) in addedRows) {
                if (n == number) check(counts[need.descriptors] == 1) { "NR-CA field $number holds the descriptors of a new row twice" }
            }
        }
        check(rrc.refs.indices.map { checkRrc.record(it) } == baseRecords) { "original NR-CA records changed" }
        val oldFields = protobufFields(rrcRaw)
        val newFields = protobufFields(newRrc)
        check(oldFields.map { it.number } == newFields.map { it.number }) { "RRC field order changed" }
        oldFields.zip(newFields).forEach { (old, new) ->
            check(old.number == 1 || old.number in RfCardEndc.NRCA_RRC || old.sameValue(new)) { "RRC field ${old.number} changed" }
        }
        check(checkRrc.bgs.copyOfRange(0, rrc.bgs.size).contentEquals(rrc.bgs)) { "original NR band groups changed" }
        for ((_, need) in addedRows) {
            val comps = checkCard.components(need.row!!)
            val resources = RfCardEndc.componentResources(comps)
            check(resources == need.resources) { "NR-CA route mismatch" }
            val reason = translator.check(comps.zip(resources!!))
            check(reason == null) { "an added NR-CA row fails its check: $reason" }
        }
        for ((offset, plan) in planned.withIndex()) {
            val bgs = checkRrc.record(rrc.refs.size + offset).first
            check(bgs == plan.newBgs) { "NR-CA record of ${plan.target} did not come out as built" }
            val table = checkCard.rows.getValue(plan.field)
            for (need in plan.needs) {
                val at = foundRow(table, checkCard.descriptors, checkCard.mappings, bgs, need.pcell)
                check(at != null) { "no row of field ${plan.field} serves ${plan.expression} with ${nrcaName(listOf(bgs[need.pcell]))} as PCell" }
                need.finalRow = at!!
            }
        }

        val targets = LinkedHashMap<String, MutableList<Variant>>()
        for (plan in planned) {
            targets.getOrPut(plan.target) { mutableListOf() }.add(
                Variant(
                    plan.donorRecordIndex, plan.expression, plan.field,
                    plan.needs.map { Row(bgGet(plan.bgs[it.pcell], "band"), it.donorRow, it.finalRow, it.status) },
                ),
            )
        }
        val appended = java.util.TreeMap<Int, Int>()
        for ((n, _) in addedRows) appended[n] = (appended[n] ?: 0) + 1
        return newRaw to Summary(
            nrcaBefore = rrc.refs.size,
            nrcaAdded = planned.size,
            nrcaAfter = refs.size,
            targets = targets,
            dropped = dropped,
            routeRowsAppended = appended,
            bandGroupsBefore = rrc.bgCount,
            bandGroupsAfter = bgList.size,
            propertiesBefore = rrc.props.size,
            propertiesAfter = props.size,
            nrResourcesBefore = card.r61.size,
            nrResourcesAfter = builder.tables.getValue(61).size,
            contiguousListsBefore = card.r65.size + card.r66.size,
            contiguousListsAfter = builder.tables.getValue(65).size + builder.tables.getValue(66).size,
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
