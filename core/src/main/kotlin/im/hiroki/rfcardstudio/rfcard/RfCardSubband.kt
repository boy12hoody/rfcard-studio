package im.hiroki.rfcardstudio.rfcard

import java.io.ByteArrayOutputStream

/**
 * Gives a card the B28 / n28 sub-bands (28A / 28B) another card of the phone defines, in cmn and RES: a port of
 * qcom-rfcard-efs-override tools/res_subband.py, which explains the fields in full (docs/findings.md, "sub-bands").
 *
 * The international cards (0550, 0850) split B28 and n28 in two; the China card 0542 does not. For every base path
 * of a split band a twin path is added (numbered after the base's last path) with the donor's sub-band 0 -> 1
 * differences applied to its chain (elements compared by the RFFE device they stand for, [PortMap]), the donor's cmn field 2.3-2.6 is copied in, and in RES the bands whose donor
 * table lists the twins get twin records. A twin path has no RF calibration of its own: the modem crashes as soon as
 * it is tuned unless calibration for it is in place ([im.hiroki.rfcardstudio.nvbk]), so this is only written with that.
 */
object RfCardSubband {
    const val LTE = 8
    const val NR = 19
    private const val NOT_SPLIT = 4L
    /** cmn band numbers of B28 and n28. */
    val SUPPORTED = setOf(LTE to 27, NR to 13)
    private const val RECORD_42 = 60
    /** cmn 1.1: 15 u32 per RFFE device. 1.2: u16 type, u16 device, u32 port, u32 index into 1.1, u32 per chain element. */
    private const val RECORD_1 = 60
    private const val RECORD_2 = 16
    private const val NONE16 = 0xFFFF
    /** The TX path of an RX record in a RES path table (u16[14..15] bits 12-23). */
    private const val NO_TX = 0xFFF

    /** B28's EARFCNs and B28 / n28's kHz, downlink and uplink: what a 2.4 / 2.6 entry spans names its band. */
    private val B28_EARFCN = setOf(9210L to 9659L, 27210L to 27659L)
    private val B28_KHZ = setOf(703000L to 748000L, 758000L to 803000L)

    /** The narrowest carrier of each 2.4 field 5 value, kHz: these give the stock switch points. */
    private val BANDWIDTH_KHZ = intArrayOf(3000, 3000, 5000, 10000, 15000, 20000, 20000)
    private val B20 = LTE to 19
    private val B28 = LTE to 27

    /**
     * RES field 4 of a modem generation: the record size, and per technology (path tables, per-band index lists) and the
     * per-band record counts.
     */
    private class ResLayout(val record: Int, val tables: Map<Int, Pair<Int, Int>>, val counts: Map<Int, Int>)

    /** In a band's count entry: the one list whose record indexes are TX ones; the others' are RX. */
    private const val TX_LIST = 6

    private val RES_LAYOUTS = listOf(
        ResLayout(104, mapOf(LTE to (30 to 21), NR to (33 to 24)), mapOf(LTE to 4, NR to 7)), // SM8750 (OnePlus 13)
        ResLayout(96, mapOf(LTE to (33 to 22), NR to (36 to 25)), mapOf(LTE to 5, NR to 8)), // SM8850 (OnePlus 15, Ace 6T)
    )

    /** What a build cannot do, said as res_subband.py says it. */
    class Refused(message: String) : IllegalArgumentException(message)

    /** A base path, its twin, and the donor paths it was matched to. */
    class Twin(
        val path: Int,
        val twin: Int,
        val donor: Int,
        val donorTwin: Int,
        val changes: List<String>,
        /** The donor path's device chain is the base path's: the same RFFE devices in order, with the same settings. */
        val sameChain: Boolean,
    )

    /** The sub-band cmn of a card: raw protobuf and the EFS layout, with what it added. */
    class Cmn(
        val raw: ByteArray,
        val efs: ByteArray,
        /** Base path -> twin path. */
        val twins: Map<Int, Int>,
        /** (technology, band) -> sub-bands, as the donor splits them. */
        val split: Map<Pair<Int, Int>, List<Int>>,
        val report: List<Twin>,
        /** The donor's own twins (its sub-band 0 path -> sub-band 1 path). */
        val donorTwins: Map<Int, Int>,
    )

    // ---------------------------------------------------------------- protobuf entries

    /** res_subband.py's [number, wire, value, raw]: raw is null once the value has been changed. */
    internal class Entry(val number: Int, val wire: Int, var varint: Long?, var bytes: ByteArray?, var raw: ByteArray?) {
        val value: ByteArray get() = requireNotNull(bytes) { "field $number is not length-delimited" }
        val num: Long get() = requireNotNull(varint) { "field $number is not a varint" }

        fun set(value: ByteArray) {
            bytes = value
            raw = null
        }

        fun set(value: Long) {
            varint = value
            raw = null
        }

        fun copy() = Entry(number, wire, varint, bytes, raw)
    }

    internal fun entries(data: ByteArray): MutableList<Entry> =
        protobufFields(data).mapTo(mutableListOf()) { Entry(it.number, it.wire, it.varint, it.bytes, data.copyOfRange(it.start, it.end)) }

    internal fun encode(number: Int, wire: Int, varint: Long?, bytes: ByteArray?): ByteArray {
        val key = encodeVarint((number.toLong() shl 3) or wire.toLong())
        return when (wire) {
            0 -> key + encodeVarint(requireNotNull(varint))
            2 -> key + encodeVarint(requireNotNull(bytes).size.toLong()) + bytes
            else -> throw IllegalArgumentException("only varint and length-delimited fields are written")
        }
    }

    internal fun join(list: List<Entry>): ByteArray {
        val out = ByteArrayOutputStream()
        for (e in list) out.write(e.raw ?: encode(e.number, e.wire, e.varint, e.bytes))
        return out.toByteArray()
    }

    private fun newEntry(number: Int, value: ByteArray) = Entry(number, 2, null, value, null)
    private fun newEntry(number: Int, value: Long) = Entry(number, 0, value, null, null)

    private fun only(list: List<Entry>, number: Int): Entry {
        val found = list.filter { it.number == number }
        if (found.size != 1) throw IllegalArgumentException("field $number: expected one entry, found ${found.size}")
        return found[0]
    }

    /** Python's `{x[0]: x[2] for x in entries(data) if x[1] == 0}.get(number, 0)`. */
    private fun varints(list: List<Entry>): Map<Int, Long> {
        val out = LinkedHashMap<Int, Long>()
        for (e in list) if (e.wire == 0) out[e.number] = e.num
        return out
    }

    /** Python's `{x[0]: x[2] for x in entries(data)}` read for a varint: a later non-varint entry hides it. */
    private fun lastVarint(list: List<Entry>, number: Int): Long {
        val last = list.lastOrNull { it.number == number } ?: return 0
        return last.varint ?: throw IllegalArgumentException("field $number is not a varint")
    }

    private fun packed(data: ByteArray): List<Long> {
        val out = mutableListOf<Long>()
        var pos = 0
        while (pos < data.size) {
            val (value, next) = readVarint(data, pos)
            out += value
            pos = next
        }
        return out
    }

    private fun pack(values: List<Long>): ByteArray {
        val out = ByteArrayOutputStream()
        for (v in values) out.write(encodeVarint(v))
        return out.toByteArray()
    }

    private fun u16s(data: ByteArray, offset: Int, count: Int) = IntArray(count) { u16le(data, offset + 2 * it) }

    private fun packU16s(values: IntArray): ByteArray {
        val out = ByteArray(values.size * 2)
        for ((i, v) in values.withIndex()) {
            if (v !in 0..0xFFFF) throw Refused("u16 value $v out of range")
            putU16le(out, 2 * i, v)
        }
        return out
    }

    /** Hex of a setting, to compare settings as Python compares bytes. */
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    // ---------------------------------------------------------------- cmn

    private class Band(val tech: Int, val band: Int, val sub: Long)

    /** (technology, band, sub-band) of each band of a 1.43 entry. */
    private fun bandEntries(entry43: ByteArray): List<Band> {
        val out = mutableListOf<Band>()
        for (e in entries(entry43)) {
            if (e.number != 2) continue
            val inner = entries(e.value)
            val sub = varints(inner)
            val bandMsg = inner.firstOrNull { it.number == 2 && it.wire == 2 }
            val band = bandMsg?.let { lastVarint(entries(it.value), 1) } ?: 0
            out += Band((sub[1] ?: 0).toInt(), band.toInt(), sub[3] ?: 0)
        }
        return out
    }

    private fun pathKind(entry43: ByteArray) = varints(entries(entry43))[1] ?: 0

    /** [entry43] with the sub-band of every split (technology, band) set to [value] (0 is written as absent). */
    private fun setSubBands(entry43: ByteArray, split: Set<Pair<Int, Int>>, value: Long): ByteArray {
        val top = entries(entry43)
        for (e in top) {
            if (e.number != 2) continue
            var inner = entries(e.value)
            val tech = (varints(inner)[1] ?: 0).toInt()
            val bandMsg = inner.firstOrNull { it.number == 2 && it.wire == 2 }
            val band = (bandMsg?.let { lastVarint(entries(it.value), 1) } ?: 0).toInt()
            if ((tech to band) !in split) continue
            val subs = inner.filter { it.number == 3 }
            if (value == 0L) {
                inner = inner.filterTo(mutableListOf()) { it.number != 3 }
            } else if (subs.isNotEmpty()) {
                subs[0].set(value)
            } else {
                val at = inner.indices.last { inner[it].number <= 2 } + 1
                inner.add(at, newEntry(3, value))
            }
            e.set(join(inner))
        }
        return join(top)
    }

    private class Element(val key: Triple<Long, Long, Long>, val setting: ByteArray, val entry: Entry)

    /** The count and the elements of a 1.44 chain; an element's key is (type, device, port). */
    private fun chainElements(chain: ByteArray): Pair<Long?, List<Element>> {
        val ents = entries(chain)
        val count = varints(ents)[1]
        val elements = mutableListOf<Element>()
        for (e in ents) {
            if (e.number != 2) continue
            val inner = entries(e.value)
            val values = varints(inner)
            val setting = inner.firstOrNull { it.number == 4 && it.wire == 2 }?.value ?: ByteArray(0)
            elements += Element(Triple(values[1] ?: 0, values[2] ?: 0, values[3] ?: 0), setting, e)
        }
        if (count != elements.size.toLong()) throw IllegalArgumentException("chain count does not match its elements")
        return count to elements
    }

    private fun withSetting(element: Entry, setting: ByteArray): Entry {
        val inner = entries(element.value)
        only(inner, 4).set(setting)
        return element.copy().also { it.set(join(inner)) }
    }

    /** [element] with another port (0 is written as absent). */
    private fun withPort(element: Entry, port: Long): Entry {
        val inner = entries(element.value).filterTo(mutableListOf()) { it.number != 3 }
        if (port != 0L) inner.add(inner.indexOfLast { it.number < 3 } + 1, newEntry(3, port))
        return element.copy().also { it.set(join(inner)) }
    }

    /** An element of a donor chain in the base card's numbers; [key] is null when the base does not have the device. */
    private class Mapped(val key: Triple<Long, Long, Long>?, val setting: ByteArray, val entry: Entry)

    /**
     * res_subband.py PortMap: a donor's chains in the base card's element numbers. The port of a chain element only counts
     * the elements of its card: B28's switch on the OnePlus 15 is (1, 52, 1) on 0305 and 0307 and (1, 52, 18) on 0310, the
     * same device each time. (type, device) and the RFFE device it stands for name the element on any card; elements of no
     * RFFE device keep their numbers.
     */
    private class PortMap(base: CmnFields, donor: CmnFields) {
        private val donorElements = donor.elements()
        /** Two elements of one device with one number cannot be told apart: null, so neither is used. */
        private val baseKeys = HashMap<Triple<Long, Long, List<Long>?>, Triple<Long, Long, Long>?>()

        init {
            for ((key, identity) in base.elements()) {
                val name = Triple(key.first, key.second, identity)
                baseKeys[name] = if (name in baseKeys) null else key
            }
        }

        fun key(key: Triple<Long, Long, Long>): Triple<Long, Long, Long>? {
            val identity = donorElements[key] ?: return key
            return baseKeys[Triple(key.first, key.second, identity)]
        }

        fun chain(raw: ByteArray): List<Mapped> = chainElements(raw).second.map { e ->
            val mapped = key(e.key)
            Mapped(mapped, e.setting, if (mapped == null || mapped == e.key) e.entry else withPort(e.entry, mapped.third))
        }

        /** A donor chain written in the base's numbers, or null when it uses a device the base does not have. */
        fun raw(raw: ByteArray): ByteArray? {
            val elements = chain(raw).iterator()
            return join(entries(raw).map { e -> if (e.number != 2) e else elements.next().let { if (it.key == null) return null else it.entry } })
        }
    }

    /** res_subband.py class Cmn: the fields of a cmn the sub-bands touch. */
    private class CmnFields(raw: ByteArray) {
        val top = entries(raw)
        val innerEntry = only(top, 1)
        val inner = entries(innerEntry.value)
        val f31Entry = only(inner, 31)
        val f31 = entries(f31Entry.value)
        val paths = f31.filter { it.number == 2 }.map { lastVarint(entries(it.value), 1).toInt() }
        val f42Entry: Entry
        val e43: List<Entry>
        val e44: List<Entry>
        val index: Map<Int, Int>
        val f2Entry: Entry
        val f2: MutableList<Entry>

        init {
            if (only(f31, 1).num != paths.size.toLong()) throw IllegalArgumentException("cmn 1.31.1 does not count the paths")
            f42Entry = only(inner, 42)
            if (f42Entry.value.size != RECORD_42 * paths.size) throw IllegalArgumentException("cmn 1.42 is not one 60-byte record per path")
            e43 = inner.filter { it.number == 43 }
            e44 = inner.filter { it.number == 44 }
            if (e43.size != paths.size || e44.size != paths.size) throw IllegalArgumentException("cmn 1.43 / 1.44 do not follow the path list")
            index = paths.withIndex().associate { it.value to it.index }
            f2Entry = only(top, 2)
            f2 = entries(f2Entry.value)
        }

        fun record42(path: Int) = u16s(f42Entry.value, index.getValue(path) * RECORD_42, RECORD_42 / 2)
        fun bands(path: Int) = bandEntries(e43[index.getValue(path)].value)
        fun kind(path: Int) = pathKind(e43[index.getValue(path)].value)
        fun chainRaw(path: Int) = e44[index.getValue(path)].value
        fun chain(path: Int) = chainElements(chainRaw(path))

        /** Chain element key -> the RFFE device it stands for (bus, manufacturer, product, revision, USIDs); null for none. */
        fun elements(): Map<Triple<Long, Long, Long>, List<Long>?> {
            val devices = only(inner, 1).value
            val records = only(inner, 2).value
            if (records.size % RECORD_2 != 0) throw IllegalArgumentException("cmn 1.2 is not a list of $RECORD_2-byte records")
            val out = LinkedHashMap<Triple<Long, Long, Long>, List<Long>?>()
            for (at in records.indices step RECORD_2) {
                val device = u32le(records, at + 8)
                val identity = if ((device + 1) * RECORD_1 > devices.size) null else {
                    val d = { i: Int -> u32le(devices, device.toInt() * RECORD_1 + 4 * i) }
                    listOf(d(4), d(6), d(7), d(8), d(9), d(11)).takeIf { it[1] in 0x100L until 0xA00L } // a manufacturer ID
                }
                out[Triple(u16le(records, at).toLong(), u16le(records, at + 2).toLong(), u32le(records, at + 4))] = identity
            }
            return out
        }

        /** (technology, band) -> sorted sub-bands, from field 2.3 (LTE) and 2.5 (NR). */
        fun splitBands(): Map<Pair<Int, Int>, List<Int>> {
            val out = LinkedHashMap<Pair<Int, Int>, MutableSet<Int>>()
            for ((number, tech) in listOf(3 to LTE, 5 to NR)) {
                for (e in f2) {
                    if (e.number != number) continue
                    val values = entries(e.value)
                    out.getOrPut(tech to lastVarint(values, 2).toInt()) { sortedSetOf() } += lastVarint(values, 1).toInt()
                }
            }
            return out.mapValues { it.value.sorted() }
        }

        /** Sub-band 0 path -> sub-band 1 path, from 1.42 u16[12..13]. */
        fun twins(): Map<Int, Int> {
            val out = LinkedHashMap<Int, Int>()
            for (path in paths) {
                val r = record42(path)
                if (r[12] == path && r[13] != NONE16) out[path] = r[13]
            }
            return out
        }

        fun serialize(): ByteArray {
            f31Entry.set(join(f31))
            innerEntry.set(join(inner))
            f2Entry.set(join(f2))
            return join(top)
        }
    }

    /** (lowest, highest) of a 2.4 / 2.6 entry's ranges. */
    private fun span(entry: Entry, low: Int, high: Int): Pair<Long, Long> {
        val ranges = entries(entry.value).filter { it.number == 2 }.map { varints(entries(it.value)) }
        return ranges.minOf { it[low] ?: 0 } to ranges.maxOf { it[high] ?: 0 }
    }

    /** res_subband.py b28_fields: the 2.3-2.6 entries of B28 and n28, whatever else the cmn splits. */
    private fun b28Fields(f2: List<Entry>): List<Entry> {
        val out = mutableListOf<Entry>()
        for (e in f2) {
            val keep = when (e.number) {
                3, 5 -> ((if (e.number == 3) LTE else NR) to lastVarint(entries(e.value), 2).toInt()) in SUPPORTED
                4 -> span(e, 1, 2) in B28_EARFCN
                // NR band 41's split (0541, 0300) has an entry with the bytes of n28's uplink; one of the two is taken.
                6 -> span(e, 2, 3) in B28_KHZ && out.none { it.number == 6 && it.raw.contentEquals(e.raw) }
                else -> false
            }
            if (keep) out += e
        }
        val counts = (3..6).associateWith { n -> out.count { it.number == n } }
        if (counts.values.any { it != 2 }) throw Refused("donor's B28 / n28 entries in field 2.3-2.6 are $counts, not two of each")
        return out
    }

    private fun keyBands(card: CmnFields, path: Int) =
        card.bands(path).map { it.tech to it.band }.sortedWith(compareBy({ it.first }, { it.second }))

    /**
     * The donor's sub-band 0 path that plays this base path's part: same direction and bands, most equal elements. Donor
     * paths that match equally are one answer when they give the twin the same chain.
     */
    private fun matchDonorPath(
        base: CmnFields, path: Int, donor: CmnFields, donorTwins: Map<Int, Int>, split: Set<Pair<Int, Int>>, ports: PortMap,
    ): Int {
        val want = keyBands(base, path)
        val kind = base.kind(path)
        val baseSet = base.chain(path).second.map { it.key to hex(it.setting) }.toSet()
        val scored = mutableListOf<Pair<Int, Int>>()
        for (d in donorTwins.keys) {
            // A path whose 1.42 u16[2] names another path is a second instance of that one (0850's 538 -> 76).
            if (donor.record42(d)[2] != d || donor.kind(d) != kind || keyBands(donor, d) != want) continue
            if (donor.bands(d).any { (it.tech to it.band) in split && it.sub != 0L }) continue
            scored += ports.chain(donor.chainRaw(d)).count { e -> e.key != null && (e.key to hex(e.setting)) in baseSet } to d
        }
        if (scored.isEmpty()) throw Refused("base path $path: no donor sub-band 0 path with its direction and bands")
        scored.sortWith(compareByDescending<Pair<Int, Int>> { it.first }.thenByDescending { it.second })
        if (scored[0].first == 0) throw Refused("base path $path: no donor path shares a chain element with it")
        val best = scored.filter { it.first == scored[0].first }.map { it.second }
        if (best.size > 1) {
            val outcomes = best.map { d ->
                try {
                    hex(twinChain(base.chainRaw(path), donor.chainRaw(d), donor.chainRaw(donorTwins.getValue(d)), ports).first)
                } catch (refused: Refused) {
                    null
                }
            }.toSet()
            if (outcomes.size > 1 || null in outcomes) throw Refused("base path $path: donor paths $best match it equally and give different twins")
        }
        return best[0]
    }

    /** The base chain with the donor's A -> B element differences applied, and what changed. */
    private fun twinChain(baseChain: ByteArray, donorA: ByteArray, donorB: ByteArray, ports: PortMap): Pair<ByteArray, List<String>> {
        val (_, baseElements) = chainElements(baseChain)
        val donorKeys = chainElements(donorA).second.map { it.key }
        if (donorKeys != chainElements(donorB).second.map { it.key }) throw Refused("donor sub-band 0 and 1 chains do not have the same elements")
        val aElements = ports.chain(donorA)
        val bElements = ports.chain(donorB)
        val out = baseElements.mapTo(mutableListOf()) { it.entry.copy() }
        val keys = baseElements.mapTo(mutableListOf()) { it.key }
        val baseSetting = LinkedHashMap<Triple<Long, Long, Long>, ByteArray>()
        for (e in baseElements) baseSetting[e.key] = e.setting
        val changes = mutableListOf<String>()
        for ((position, pair) in aElements.zip(bElements).withIndex()) {
            val (a, b) = pair
            if (a.setting.contentEquals(b.setting)) continue
            val key = a.key ?: throw Refused("donor element ${donorKeys[position]}: the base card does not have that device")
            val has = baseSetting[key]
            if (has != null) {
                if (!has.contentEquals(a.setting)) {
                    throw Refused("element $key: base setting ${hex(has)} is not the donor's sub-band 0 one ${hex(a.setting)}")
                }
                val i = keys.indexOf(key)
                out[i] = withSetting(out[i], b.setting)
                changes += "$key ${hex(a.setting)}->${hex(b.setting)}"
            } else {
                // Inserted only when the base chain does not use that device at all: the same device on another port
                // means the front end is wired differently (0550's B28 switch is on port 1, 0542's on port 0).
                val other = baseSetting.keys.filter { it.first == key.first && it.second == key.second }
                if (other.isNotEmpty()) throw Refused("element $key: the base chain has that device on $other; wired differently")
                val before = aElements.subList(0, position).mapNotNull { it.key }.filter { it in keys }
                val at = if (before.isEmpty()) 0 else keys.indexOf(before.last()) + 1
                out.add(at, b.entry.copy())
                keys.add(at, key)
                changes += "$key ${hex(b.setting)} inserted"
            }
        }
        val ents = entries(baseChain)
        val first = ents.indexOfFirst { it.number == 2 }
        if (ents.subList(first, ents.size).any { it.number != 2 }) throw Refused("chain has fields after its elements; layout not handled")
        val head = ents.subList(0, first).map { it.copy() }
        only(head, 1).set(out.size.toLong())
        return join(head + out) to changes
    }

    /** How the donor cmn splits B28 and n28, or null when it does not split both. */
    fun donorSplit(donorCmnRaw: ByteArray): Map<Pair<Int, Int>, List<Int>>? =
        runCatching { CmnFields(donorCmnRaw).splitBands() }.getOrNull()?.filterKeys { it in SUPPORTED }?.takeIf { it.keys == SUPPORTED }

    /** res_subband.py add_cmn_sub_bands, then its cmn checks. [metadataByte] is the base card's cmn item's. */
    fun cmn(baseCmnRaw: ByteArray, donorCmnRaw: ByteArray, metadataByte: Int): Cmn {
        val base = CmnFields(baseCmnRaw)
        val donor = CmnFields(donorCmnRaw)
        val all = donor.splitBands()
        if (all.isEmpty()) throw Refused("donor cmn defines no sub-bands (field 2.3 / 2.5)")
        if (!all.keys.containsAll(SUPPORTED)) throw Refused("donor splits ${all.keys.map(::bandName)}, not both B28 and n28")
        val split = all.filterKeys { it in SUPPORTED }
        if (base.splitBands().keys.any { it in SUPPORTED }) throw Refused("base cmn already splits B28 or n28")
        val donorTwins = donor.twins()
        val splitKeys = split.keys
        val ports = PortMap(base, donor)
        val plan = mutableListOf<Triple<Int, Int, Int>>()
        for (path in base.paths) {
            val subs = base.bands(path).filter { (it.tech to it.band) in splitKeys }.map { it.sub }
            if (subs.isEmpty()) continue
            if (subs.any { it != NOT_SPLIT }) throw Refused("base path $path: sub-band $subs where $NOT_SPLIT (not split) was expected")
            val d = matchDonorPath(base, path, donor, donorTwins, splitKeys, ports)
            plan += Triple(path, d, donorTwins.getValue(d))
        }
        if (plan.isEmpty()) throw Refused("base has no path of a split band")
        val firstNew = base.paths.maxOf { it } + 1
        val twins = LinkedHashMap<Int, Int>()
        for ((i, p) in plan.withIndex()) twins[p.first] = firstNew + i

        val records = base.f42Entry.value.copyOf()
        val newRecords = ByteArrayOutputStream()
        val new43 = mutableListOf<Entry>()
        val new44 = mutableListOf<Entry>()
        val report = mutableListOf<Twin>()
        for ((path, d, dTwin) in plan) {
            val twin = twins.getValue(path)
            val i = base.index.getValue(path)
            val r = base.record42(path)
            r[12] = path
            r[13] = twin
            System.arraycopy(packU16s(r), 0, records, i * RECORD_42, RECORD_42)
            val t = r.copyOf()
            t[2] = when {
                r[2] == path -> twin
                r[2] in twins -> twins.getValue(r[2])
                else -> throw Refused("path $path: 1.42 names path ${r[2]}, which gets no twin")
            }
            newRecords.write(packU16s(t))
            val same = ports.raw(donor.chainRaw(d)).contentEquals(base.chainRaw(path))
            val a43 = base.e43[i].value
            base.e43[i].set(setSubBands(a43, splitKeys, 0))
            new43 += newEntry(43, setSubBands(a43, splitKeys, 1))
            val (chain, changes) = twinChain(base.e44[i].value, donor.e44[donor.index.getValue(d)].value, donor.e44[donor.index.getValue(dTwin)].value, ports)
            new44 += newEntry(44, chain)
            report += Twin(path, twin, d, dTwin, changes, same)
        }
        base.f42Entry.set(records + newRecords.toByteArray())

        val last31 = base.f31.indices.last { base.f31[it].number == 2 }
        for ((k, p) in plan.withIndex()) base.f31.add(last31 + 1 + k, newEntry(2, encode(1, 0, twins.getValue(p.first).toLong(), null)))
        only(base.f31, 1).set((base.paths.size + plan.size).toLong())
        for ((number, added) in listOf(43 to new43, 44 to new44)) {
            val last = base.inner.indices.last { base.inner[it].number == number }
            base.inner.addAll(last + 1, added)
        }
        // Fields stay in number order, B28's entries ahead of what the base splits itself, as the stock cards have them.
        val donorPart = b28Fields(donor.f2)
        for (number in 3..6) {
            val at = (base.f2.indices.lastOrNull { base.f2[it].number < number } ?: -1) + 1
            base.f2.addAll(at, donorPart.filter { it.number == number }.map { it.copy() })
        }
        val raw = base.serialize()

        checkCmn(baseCmnRaw, raw, donorCmnRaw, twins, splitKeys)
        return Cmn(raw, RfCardMbn.toEfs(RfCardMbn.buildDat(raw, metadataByte)), twins, split, report, donorTwins)
    }

    /** res_subband.py check, the cmn half. */
    private fun checkCmn(baseRaw: ByteArray, newRaw: ByteArray, donorRaw: ByteArray, twins: Map<Int, Int>, split: Set<Pair<Int, Int>>) {
        val old = CmnFields(baseRaw)
        val new = CmnFields(newRaw)
        val donor = CmnFields(donorRaw)
        fun fail(what: String): Nothing = throw IllegalStateException("sub-band cmn check: $what")
        if (new.paths != old.paths + twins.values.sorted()) fail("path list")
        if (new.paths != new.paths.sorted()) fail("path list order")
        if (new.twins() != old.twins() + twins) fail("1.42 sub-band groups")
        val added = b28Fields(donor.f2).map { it.raw?.toList() }
        if (b28Fields(new.f2).map { it.raw?.toList() } != added) fail("field 2: B28 / n28")
        val rest = new.f2.mapTo(mutableListOf()) { it.raw?.toList() }
        added.forEach { rest.remove(it) }
        if (rest != old.f2.map { it.raw?.toList() }) fail("field 2: the base's own entries")
        if (new.f2.map { it.number } != new.f2.map { it.number }.sorted()) fail("field 2 order")
        for (path in old.paths) {
            if (path in twins) continue
            val i = old.index.getValue(path)
            val j = new.index.getValue(path)
            if (!old.e43[i].raw.contentEquals(new.e43[j].raw) || !old.e44[i].raw.contentEquals(new.e44[j].raw)) fail("path $path changed")
            if (!old.record42(path).contentEquals(new.record42(path))) fail("1.42 of $path changed")
        }
        for ((path, twin) in twins) {
            if (new.bands(path).filter { (it.tech to it.band) in split }.map { it.sub }.toSet() != setOf(0L)) fail("path $path sub-band")
            if (new.bands(twin).filter { (it.tech to it.band) in split }.map { it.sub }.toSet() != setOf(1L)) fail("twin $twin sub-band")
            if (new.kind(twin) != new.kind(path)) fail("twin $twin direction")
            new.chain(twin)
        }
    }

    // ---------------------------------------------------------------- a board without a 28B part

    /** A range of a 2.4 / 2.6 entry: its entry, its fields, and their values. */
    private class Range(val entry: Entry) {
        val fields = entries(entry.value)
        val values = varints(fields)
        val half get() = values[3] ?: 0
        val width get() = (values[5] ?: 0).toInt()
    }

    /**
     * res_subband.py keep_lower_half: a carrier stays in sub-band 0 as long as it fits there (2.6's kHz). The stock tables
     * move it to sub-band 1 as soon as it fits in that one, which takes 778-783 MHz off the 28A part.
     */
    private fun keepLowerHalf(cmn: CmnFields) {
        val fields = b28Fields(cmn.f2)
        for (e in cmn.f2.filter { it.number == 4 && span(it, 1, 2) in B28_EARFCN }) {
            val (first, _) = span(e, 1, 2)
            val (low, high) = if (first == 9210L) 758000L to 803000L else 703000L to 748000L
            val limits = fields.first { it.number == 6 && span(it, 2, 3) == low to high }
            val top = entries(limits.value).filter { it.number == 2 }.map { varints(entries(it.value)) }.first { (it[1] ?: 0) == 0L }.getValue(3)
            val outer = entries(e.value)
            val ranges = outer.filter { it.number == 2 }.map(::Range)
            val halves = listOf(0L, 1L).map { half -> ranges.filter { it.half == half }.associateBy { it.width } }
            if (halves.any { it.keys != BANDWIDTH_KHZ.indices.toSet() }) throw Refused("field 2.4 does not have one switch point per bandwidth")
            for (width in BANDWIDTH_KHZ.indices) {
                val lower = halves[0].getValue(width)
                val upper = halves[1].getValue(width)
                val now = lower.values.getValue(2)
                if (upper.values[1] != now + 1) throw Refused("field 2.4: the sub-bands do not follow each other")
                val last = maxOf(now, first + (top - BANDWIDTH_KHZ[width] / 2 - low) / 100)
                if (last == now) continue
                only(lower.fields, 2).set(last)
                only(upper.fields, 1).set(last + 1)
                lower.entry.set(join(lower.fields))
                upper.entry.set(join(upper.fields))
            }
            e.set(join(outer))
        }
    }

    /** res_subband.py borrow_b20_port: each RX twin whose devices one B20 RX path uses too gets that path's chain. Returns twin -> B20 path. */
    private fun borrowB20Port(cmn: CmnFields, twins: Collection<Int>): Map<Int, Int> {
        fun devices(path: Int) = cmn.chain(path).second.map { it.key }
        fun receives(path: Int) = cmn.record42(path)[0] == 0
        val b20 = cmn.paths.filter { path -> receives(path) && cmn.bands(path).any { (it.tech to it.band) == B20 } }
        val out = LinkedHashMap<Int, Int>()
        for (twin in twins.sorted().filter(::receives)) {
            val source = b20.filter { devices(it) == devices(twin) }.singleOrNull() ?: continue
            if (cmn.chainRaw(twin).contentEquals(cmn.chainRaw(source))) continue
            cmn.e44[cmn.index.getValue(twin)].set(cmn.chainRaw(source))
            out[twin] = source
        }
        return out
    }

    /** res_subband.py take_28a_port: each twin with LTE B28 gets the chain of the path it is the twin of. Returns twin -> that path. */
    private fun take28aPort(cmn: CmnFields, twins: Map<Int, Int>): Map<Int, Int> {
        val out = LinkedHashMap<Int, Int>()
        for ((path, twin) in twins.toSortedMap()) {
            if (cmn.bands(twin).none { (it.tech to it.band) == B28 }) continue
            if (cmn.chainRaw(twin).contentEquals(cmn.chainRaw(path))) continue
            cmn.e44[cmn.index.getValue(twin)].set(cmn.chainRaw(path))
            out[twin] = path
        }
        return out
    }

    /** What 28B runs through on a board without a part for it ([without28bPart]). */
    enum class UpperPort {
        /** The port the donor names, where such a board has nothing. */
        DONOR,

        /**
         * Receiving through B20's port where the card has a B20 path on the same devices: its filter (791-821 MHz) passes
         * most of 783-803 MHz. No transmitting.
         */
        B20,

        /**
         * LTE's 28B on 28A's own part, receiving and transmitting, as the card has it without the split. On the China
         * OnePlus 13 that part received 9560 (783-803 MHz) as well as B20's (2026-12-18); of 9560's uplink (728-748 MHz) it
         * passes what lies below 733 MHz.
         */
        LOWER,
    }

    /**
     * [cmn] for a board without a part for 28B, as the China OnePlus 13 (measured 2026-12-17; docs/rf-card-override.md).
     * What fits in 28A stays there, as the card does without the split, and 28B goes through [port]. Only field 2.4 and
     * the twins' chains change; the paths of 28A, the twins' calibration and RES stay as they are.
     */
    fun without28bPart(cmn: Cmn, port: UpperPort): Cmn {
        val fields = CmnFields(cmn.raw)
        keepLowerHalf(fields)
        val borrowed = when (port) {
            UpperPort.DONOR -> emptyMap()
            UpperPort.B20 -> borrowB20Port(fields, cmn.twins.values)
            UpperPort.LOWER -> take28aPort(fields, cmn.twins)
        }
        val raw = fields.serialize()

        val old = CmnFields(cmn.raw)
        val new = CmnFields(raw)
        fun rest(list: List<Entry>, changed: Int) = list.filter { it.number != changed }.map { it.number to it.raw?.toList() }
        check(rest(old.f2, 4) == rest(new.f2, 4)) { "28B cmn check: field 2 outside 2.4" }
        check(rest(old.inner, 44) == rest(new.inner, 44)) { "28B cmn check: field 1 outside 1.44" }
        check(old.paths.filter { !old.chainRaw(it).contentEquals(new.chainRaw(it)) }.toSet() == borrowed.keys) { "28B cmn check: chains" }
        check(cmn.twins.values.containsAll(borrowed.keys)) { "28B cmn check: a path that is no twin" }
        return Cmn(raw, efsOf(raw), cmn.twins, cmn.split, cmn.report, cmn.donorTwins)
    }

    /** Each path's device chain (field 1.44) as the cmn has it. */
    fun chainsOf(cmnRaw: ByteArray): Map<Int, ByteArray> = CmnFields(cmnRaw).let { cmn -> cmn.paths.associateWith { cmn.chainRaw(it) } }

    /** The half of B28 (0: 28A, 1: 28B) a split cmn puts an LTE carrier in, by its EARFCN and 2.4's bandwidth index; null outside B28. */
    fun halfOf(cmnRaw: ByteArray, earfcn: Int, width: Int): Int? = b28Fields(CmnFields(cmnRaw).f2).filter { it.number == 4 }
        .flatMap { e -> entries(e.value).filter { it.number == 2 }.map(::Range) }
        .firstOrNull { it.width == width && earfcn in (it.values[1] ?: 0)..(it.values[2] ?: 0) }?.half?.toInt()

    // ---------------------------------------------------------------- RES field 4

    private fun bandKey(entry21: ByteArray): Pair<Int, Int> {
        val values = entries(only(entries(entry21), 1).value)
        val tech = (varints(values)[1] ?: 0).toInt()
        val bandMsg = values.firstOrNull { it.number == 2 && it.wire == 2 }
        val band = (bandMsg?.let { lastVarint(entries(it.value), 1) } ?: 0).toInt()
        return tech to band
    }

    private class BandTables(val indexParent: Entry, val order: Map<Pair<Int, Int>, Int>, val tables: List<Entry>)

    /** The layout whose index lists are keyed by the technology they stand for, one per path table. */
    private fun resLayout(f4: List<Entry>): ResLayout {
        val found = RES_LAYOUTS.filter { layout ->
            layout.tables.all { (tech, numbers) ->
                val parent = f4.filter { it.number == numbers.second && it.wire == 2 }.singleOrNull() ?: return@all false
                val keys = runCatching { entries(parent.value).filter { it.number == 2 }.map { bandKey(it.value) } }.getOrNull()
                !keys.isNullOrEmpty() && keys.all { it.first == tech } && keys.size == f4.count { it.number == numbers.first }
            }
        }
        return found.singleOrNull() ?: throw Refused("RES field 4 has none of the known layouts")
    }

    /** A technology's per-band index entry and path tables, in their shared order. */
    private fun bandTables(f4: List<Entry>, tech: Int, layout: ResLayout): BandTables {
        val (tableNo, indexNo) = layout.tables.getValue(tech)
        val indexParent = only(f4, indexNo)
        val items = entries(indexParent.value).filter { it.number == 2 }
        val tables = f4.filter { it.number == tableNo }
        if (items.size != tables.size) throw IllegalArgumentException("4.$indexNo and 4.$tableNo do not have the same number of bands")
        val order = LinkedHashMap<Pair<Int, Int>, Int>()
        for ((k, item) in items.withIndex()) order[bandKey(item.value)] = k
        return BandTables(indexParent, order, tables)
    }

    private fun tableRecords(table: Entry, size: Int): LinkedHashMap<Int, List<IntArray>> {
        val out = LinkedHashMap<Int, List<IntArray>>()
        for (e in entries(table.value)) {
            if (e.wire != 2 || e.value.size % size != 0) throw IllegalArgumentException("path table sub-field is not a list of $size-byte records")
            out[e.number] = (0 until e.value.size / size).map { u16s(e.value, it * size, size / 2) }
        }
        return out
    }

    /**
     * How the donor places its twins: true where each run of one path's records is followed by its twin's (SM8750's
     * 0850: A A a a B B b b), false where a whole block is followed by its twins (SM8850's 0360: A A B B a a b b).
     */
    private fun twinsFollowRuns(rows: List<IntArray>, twins: Map<Int, Int>): Boolean {
        val i = rows.indexOfFirst { it[4] in twins }
        if (i < 0) throw Refused("the donor's RX table lists no sub-band 0 path")
        var j = i
        while (j < rows.size && rows[j][4] == rows[i][4]) j++
        return j < rows.size && rows[j][4] == twins[rows[i][4]]
    }

    private fun runs(keys: List<Any?>): List<IntRange> {
        val out = mutableListOf<IntRange>()
        var i = 0
        while (i < keys.size) {
            var j = i
            while (j < keys.size && keys[j] == keys[i]) j++
            out += i until j
            i = j
        }
        return out
    }

    /**
     * [rows] as consecutive groups after each of which its twins go. A block is the rows whose u16[8] / u16[9] name each
     * other's: those of one pair of antennas. A TX row belongs to the RX block it names.
     */
    private fun recordGroups(rows: List<IntArray>, rxRows: List<IntArray>, byRun: Boolean): List<IntRange> {
        if (byRun) return runs(rows.map { it[4] })
        val block = mutableListOf<Int>()
        var start = 0
        var reach = 0
        for ((i, r) in rxRows.withIndex()) {
            if (i > reach) start = i
            reach = maxOf(reach, i, intArrayOf(8, 9).filter { r[it] != NONE16 }.maxOfOrNull { r[it] } ?: i)
            block += start
        }
        if (rows === rxRows) return runs(block)
        return runs(rows.map { r -> (if (r[8] != NONE16) block[r[8]] else null) to (r[13] shr 8) })
    }

    /** 4.4 / 4.7 (SM8850: 4.5 / 4.8) and its band items, in the path tables' order. */
    private class Counts(val parent: Entry, val inner: List<Entry>) {
        val items = inner.filter { it.number == 2 && it.wire == 2 }
    }

    private fun counts(f4: List<Entry>, tech: Int, layout: ResLayout): Counts {
        val parent = only(f4, layout.counts.getValue(tech))
        return Counts(parent, entries(parent.value))
    }

    /** res_subband.py check_counts: every band's counts are its table's, as on every stock card. */
    private fun checkCounts(f4: List<Entry>, layout: ResLayout) {
        for (tech in layout.tables.keys) {
            val bt = bandTables(f4, tech, layout)
            val items = counts(f4, tech, layout).items
            if (items.map { bandKey(it.value) } != bt.order.entries.sortedBy { it.value }.map { it.key }) throw IllegalStateException("sub-band RES check: count entries do not follow the tables")
            for ((item, table) in items.zip(bt.tables)) {
                val records = tableRecords(table, layout.record)
                val said = entries(item.value).filter { it.number == 3 }.map { (varints(entries(it.value))[1] ?: 0).toInt() }
                if (said != listOf(records[1]?.size ?: 0, records[2]?.size ?: 0)) throw IllegalStateException("sub-band RES check: band ${bandKey(item.value)} record counts")
            }
        }
    }

    /**
     * res_subband.py update_counts: a band's count entry after its table grew. On every stock card that splits n28 each
     * list element also has fields 8 and 9, the same on all of them; they are taken from the donor.
     */
    private fun updateCounts(item: Entry, donorItem: Entry, sizes: List<Int>, rxNew: Map<Int, Int>, txNew: Map<Int, Int>) {
        fun elements(entry: Entry) = entries(entry.value).filter { it.number == 4 }.flatMap { entries(it.value) }.filter { it.number == 2 && it.wire == 2 }
        val marks = elements(donorItem).map { y -> hex(join(entries(y.value).filter { it.number == 8 || it.number == 9 })) to y }.distinctBy { it.first }
        if (marks.size != 1 || elements(item).any { y -> entries(y.value).any { it.number >= 8 } }) throw Refused("the split band's count entry is not marked as on the stock cards")
        val mark = entries(marks[0].second.value).filter { it.number == 8 || it.number == 9 }
        val inner = entries(item.value)
        val totals = inner.filter { it.number == 3 }
        if (totals.size != sizes.size) throw Refused("the split band's count entry has ${totals.size} counts")
        for ((e, size) in totals.zip(sizes)) {
            val fields = entries(e.value)
            only(fields, 1).set(size.toLong())
            e.set(join(fields))
        }
        for ((k, e) in inner.filter { it.number == 4 }.withIndex()) {
            val fields = entries(e.value)
            if (fields.isEmpty()) continue
            val map = if (k == TX_LIST) txNew else rxNew
            for (y in fields) {
                if (y.number != 2 || y.wire != 2) continue
                val element = entries(y.value)
                // Absent: record 0, which stays first.
                for (x in element) if (x.number == 1) x.set((map[x.num.toInt()] ?: throw Refused("the split band's count entry names record ${x.num}")).toLong())
                y.set(join(element + mark.map { it.copy() }))
            }
            e.set(join(fields))
        }
        item.set(join(inner))
    }

    /**
     * res_subband.py donor_pair_ids: the base's pair id -> the donor's, where the donor gave its split band ids of its own
     * (0543's n28 has 18-1b where 0542's shares c / d with the other low bands) and the base uses none of them on another
     * band ([taken]); else empty.
     */
    private fun donorPairIds(rows: List<IntArray>, donorRows: List<IntArray>, donorTwins: Map<Int, Int>, taken: Set<Int>): Map<Int, Int> {
        fun ids(list: List<IntArray>) = list.map { it[12] }.filter { it != NONE16 }.distinct().sorted()
        val base = ids(rows)
        val lower = ids(donorRows.filter { it[4] in donorTwins })
        return if (base.size != lower.size || ids(donorRows).any { it in taken }) emptyMap() else base.zip(lower).toMap()
    }

    /**
     * A path table record's (path, TX path): u16[14..15] as one u32, bits 0-11 and 12-23. The TX path is the path itself on
     * TX records and [NO_TX] on RX ones, on every record of the 254 stock cards read (docs/findings.md, 2026-12-17).
     */
    private fun recordPaths(record: IntArray) = (record[14] and 0xFFF) to ((record[14] shr 12) or ((record[15] and 0xFF) shl 4))

    private fun setRecordPaths(record: IntArray, path: Int, txPath: Int) {
        record[14] = ((txPath and 0xF) shl 12) or path
        record[15] = (record[15] and 0xFF00) or (txPath shr 4)
    }

    private class Rule(val step: Int, val maps: Map<Int, Map<Int, Int>>)

    /** Per sub-table, the donor's A -> B rules: u16[12] step, and value maps of the other columns but the path ones. */
    private fun donorRules(records: Map<Int, List<IntArray>>, twins: Map<Int, Int>): Map<Int, Rule> {
        val rules = LinkedHashMap<Int, Rule>()
        for ((sub, rows) in records) {
            val pairs = mutableListOf<Pair<IntArray, IntArray>>()
            for (a in rows) {
                val twin = twins[a[4]] ?: continue
                for (b in rows) if (b[4] == twin && b[13] == a[13] && b[5] == a[5] && b[6] == a[6]) pairs += a to b
            }
            if (pairs.isEmpty()) continue
            val steps = pairs.filter { it.first[12] != NONE16 }.map { it.second[12] - it.first[12] }.toSet()
            if (steps.size > 1) throw Refused("donor sub-table $sub: pair ids step by ${steps.sorted()}")
            val maps = LinkedHashMap<Int, Map<Int, Int>>()
            for (col in rows[0].indices) {
                if (col in setOf(4, 8, 9, 12, 14, 15)) continue
                val seen = LinkedHashMap<Int, MutableSet<Int>>()
                for ((a, b) in pairs) seen.getOrPut(a[col]) { linkedSetOf() } += b[col]
                val consistent = LinkedHashMap<Int, Int>()
                for ((k, v) in seen) if (v.size == 1 && v.first() != k) consistent[k] = v.first()
                if (consistent.isNotEmpty()) maps[col] = consistent
            }
            rules[sub] = Rule(steps.firstOrNull() ?: 0, maps)
        }
        return rules
    }

    /**
     * res_subband.py add_res_twins and its RES checks: [resRaw] (raw protobuf) with twin records for the bands whose
     * donor table lists the donor's twins. Returns the new raw RES; with nothing to add it is [resRaw] re-encoded.
     */
    fun res(resRaw: ByteArray, donorResRaw: ByteArray, cmn: Cmn): ByteArray {
        val baseTwins = cmn.twins
        val donorTwins = cmn.donorTwins
        val top = entries(resRaw)
        val f4Entry = only(top, 4)
        val f4 = entries(f4Entry.value)
        val donorF4 = entries(only(entries(donorResRaw), 4).value)
        val layout4 = resLayout(f4)
        if (resLayout(donorF4) !== layout4) throw Refused("the donor's RES field 4 has another layout")
        val size = layout4.record
        val ids12 = f4.filter { it.number in layout4.tables.getValue(LTE).first..layout4.tables.getValue(NR).first }
            .map { e -> e to tableRecords(e, size).values.flatten().map { it[12] }.toSet() }
        val used12 = ids12.flatMap { it.second }.toSet()
        // Then the donor's record ids fit this card too.
        val sameFrontEnd = cmn.report.all { it.sameChain }
        for ((tech, band) in cmn.split.keys.sortedWith(compareBy({ it.first }, { it.second }))) {
            if (tech !in layout4.tables) continue
            val bt = bandTables(f4, tech, layout4)
            val dt = bandTables(donorF4, tech, layout4)
            val k = bt.order[tech to band] ?: continue
            val dk = dt.order[tech to band] ?: continue
            val donorRecords = tableRecords(dt.tables[dk], size)
            val donorListed = donorRecords.values.flatten().map { it[4] }.toSet()
            if ((donorListed intersect donorTwins.values.toSet()).isEmpty()) continue // left as they are
            val rules = donorRules(donorRecords, donorTwins)
            val table = bt.tables[k]
            val records = tableRecords(table, size)
            val rxRows = records.getValue(1)
            val byRun = twinsFollowRuns(donorRecords.getValue(1), donorTwins)
            val taken = ids12.filter { it.first !== table }.flatMap { it.second }.toSet() - NONE16
            val pairIds = if (sameFrontEnd) donorPairIds(rxRows, donorRecords.getValue(1), donorTwins, taken) else emptyMap()
            var rxNew: Map<Int, Int>? = null
            var rxTwin: Map<Int, Int>? = null
            var txNew: Map<Int, Int>? = null
            val newTables = HashMap<Int, List<IntArray>>()
            for (sub in records.keys.sorted()) {
                val rows = records.getValue(sub)
                val rule = rules[sub]
                val newIndex = HashMap<Int, Int>()
                val twinIndex = HashMap<Int, Int>()
                val layout = mutableListOf<Pair<Boolean, Int>>() // (twin, row)
                for (group in recordGroups(rows, rxRows, byRun)) {
                    for (r in group) {
                        newIndex[r] = layout.size
                        layout += false to r
                    }
                    for (r in group) {
                        if (rows[r][4] !in baseTwins) continue
                        if (rule == null) throw Refused("band $band: the donor has no rule for sub-table $sub")
                        twinIndex[r] = layout.size
                        layout += true to r
                    }
                }
                // TX records index the RX records; RX records index their own table.
                val refNew = if (sub == 1) newIndex else rxNew
                val refTwin = if (sub == 1) twinIndex else rxTwin
                if (refNew == null || refTwin == null) throw Refused("a TX table came before its RX table")
                val out = mutableListOf<IntArray>()
                for ((twin, row) in layout) {
                    val r = rows[row].copyOf()
                    r[12] = pairIds[r[12]] ?: r[12]
                    for (col in intArrayOf(8, 9)) {
                        if (r[col] == NONE16) continue
                        r[col] = if (twin && r[col] in refTwin) refTwin.getValue(r[col]) else refNew[r[col]]
                            ?: throw Refused("band $band: record index ${r[col]} names no record")
                    }
                    if (twin) {
                        rule!!
                        r[4] = baseTwins.getValue(r[4])
                        if (r[12] != NONE16) {
                            r[12] += rule.step
                            if (r[12] in (if (pairIds.isEmpty()) used12 else taken)) throw Refused("band $band: pair id ${r[12]} is already used by the base")
                        }
                        val (path, txPath) = recordPaths(r)
                        fun twinOf(p: Int) = baseTwins[p] ?: throw Refused("band $band: u16[14..15] names path $p, which has no twin")
                        setRecordPaths(r, twinOf(path), if (txPath == NO_TX) NO_TX else twinOf(txPath))
                        for ((col, mapping) in rule.maps) {
                            mapping[r[col]]?.let { r[col] = it }
                        }
                    }
                    out += r
                }
                newTables[sub] = out
                if (sub == 1) {
                    rxNew = newIndex
                    rxTwin = twinIndex
                } else {
                    txNew = newIndex
                }
            }
            val tbl = entries(table.value)
            for (e in tbl) {
                val rows = newTables.getValue(e.number)
                val bytes = ByteArrayOutputStream()
                for (r in rows) bytes.write(packU16s(r))
                e.set(bytes.toByteArray())
            }
            table.set(join(tbl))
            // The band's index lists point at RX records.
            val parent = entries(bt.indexParent.value)
            val item = parent.filter { it.number == 2 }[k]
            val inner = entries(item.value)
            for (e in inner) {
                if (e.number != 3) continue
                val lists = entries(e.value)
                for (x in lists) {
                    if (x.number != 1 || x.wire != 2) continue
                    val combo = entries(x.value)
                    for (y in combo) {
                        if (y.wire == 2 && (y.number == 3 || y.number == 5)) {
                            y.set(pack(packed(y.value).map { (rxNew!![it.toInt()] ?: throw Refused("band $band: index list names record $it")).toLong() }))
                        }
                    }
                    x.set(join(combo))
                }
                e.set(join(lists))
            }
            item.set(join(inner))
            bt.indexParent.set(join(parent))
            val counts = counts(f4, tech, layout4)
            updateCounts(counts.items[k], counts(donorF4, tech, layout4).items[dk], listOf(1, 2).map { newTables[it]?.size ?: 0 }, rxNew!!, txNew.orEmpty())
            counts.parent.set(join(counts.inner))
        }
        f4Entry.set(join(f4))
        val out = join(top)
        checkRes(resRaw, out, CmnFields(cmn.raw).index.keys)
        return out
    }

    /** res_subband.py check, the RES half: nothing outside field 4 changed, every record index is in range and names [paths]. */
    private fun checkRes(baseRaw: ByteArray, newRaw: ByteArray, paths: Set<Int>) {
        fun fail(what: String): Nothing = throw IllegalStateException("sub-band RES check: $what")
        val strip = { raw: ByteArray -> entries(raw).filter { it.number != 4 }.map { it.number to it.raw!!.toList() } }
        if (strip(baseRaw) != strip(newRaw)) fail("RES outside field 4 changed")
        val f4 = entries(only(entries(newRaw), 4).value)
        val layout4 = resLayout(f4)
        checkCounts(f4, layout4)
        for ((tech, tables) in layout4.tables) {
            for (e in f4) {
                if (e.number != tables.first) continue
                val records = tableRecords(e, layout4.record)
                val nRx = records[1]?.size ?: 0
                for ((sub, rows) in records) for (r in rows) {
                    val (path, txPath) = recordPaths(r)
                    if (path !in paths) fail("4.${tables.first}: path $path is not in the cmn")
                    if (txPath != (if (sub == 1) NO_TX else path)) fail("4.${tables.first}: path $path names TX path $txPath")
                }
                for (rows in records.values) for (r in rows) for (col in intArrayOf(8, 9)) {
                    if (r[col] != NONE16 && r[col] >= nRx) fail("4.${tables.first} ($tech): index ${r[col]} out of range")
                }
            }
        }
    }

    /** Where a card's sub-bands come from: the donor, the sub-band cmn built with it, and the donor's raw RES. */
    class Source(
        val card: String,
        val donor: String,
        val cmn: Cmn,
        val donorResRaw: ByteArray,
        /** How many of the card's [paths], on any band, the donor has too: same direction, bands and device chain. */
        val sharedPaths: Int,
        val paths: Int,
    ) {
        /**
         * Every B28 / n28 path of the card has the donor path's device chain, device for device, and the donor has at least a
         * third of all the card's paths. Then the donor's sub-band 1 settings are this board's too: building the split of the
         * stock cards that have one (OnePlus 13, 15, Ace 6T, POCO F8 Ultra) from another such card gave the stock settings 171
         * times of 171. The same B28 chains on a board less alike gave wrong ones 15 times of 15 (at most 25 % shared), and
         * from a donor that only partly matches 86 of 418 were right (docs/findings.md, leave-one-out, 2026-12-17).
         */
        val sameFrontEnd get() = cmn.report.all { it.sameChain } && sharedPaths * 3 >= paths

        /** [RfCardSubband.without28bPart] on this source's cmn. */
        fun without28bPart(port: UpperPort) = Source(card, donor, without28bPart(cmn, port), donorResRaw, sharedPaths, paths)
    }

    /** Direction, bands and device chain of every path; [chain] null leaves a path out. */
    private fun pathKeys(cmn: CmnFields, chain: (ByteArray) -> ByteArray?) =
        cmn.paths.mapNotNull { path -> chain(cmn.chainRaw(path))?.let { Triple(cmn.kind(path), keyBands(cmn, path), hex(it)) } }

    /**
     * The card whose split [card] takes, of [cards] (card -> MBN): it must go through on both sides, the cmn and the RES
     * twin records on the card's own RES (0682's cmn goes through for 0542, its RES does not). A card with the same front
     * end comes first ([Source.sameFrontEnd]), of several the one most like the whole card (0543 for 0542); then the first
     * that fits. Null when none does.
     */
    fun pickDonor(card: String, cards: Map<String, ByteArray>): Source? = choose(card, tryDonors(card, cards))

    /** [pickDonor] from what [tryDonors] found. */
    fun choose(card: String, tries: Map<String, Result<Source>>): Source? {
        val found = tries.values.mapNotNull { it.getOrNull() }
        return found.filter { it.sameFrontEnd }.maxByOrNull { it.sharedPaths } ?: found.firstOrNull()
    }

    /** Every other card tried as a donor, in card order: card -> the source, or why it cannot give one. */
    fun tryDonors(card: String, cards: Map<String, ByteArray>): Map<String, Result<Source>> =
        cards.keys.sorted().filter { it != card }.associateWith { tryDonor(card, it, cards) }

    private fun tryDonor(card: String, donor: String, cards: Map<String, ByteArray>): Result<Source> = runCatching {
        val baseDats = RfCardMbn.rfcardDats(cards.getValue(card))
        val baseCmn = baseDats.firstOrNull { it.name.endsWith("_cmn.dat") } ?: throw Refused("card $card has no cmn")
        val baseRes = baseDats.firstOrNull { it.name.endsWith("_res.dat") } ?: throw Refused("card $card has no res")
        val dats = RfCardMbn.rfcardDats(cards.getValue(donor))
        val donorCmn = RfCardZlib.decompress(dats.first { it.name.endsWith("_cmn.dat") }.efs, 5)
        if (donorSplit(donorCmn) == null) {
            val split = runCatching { splitBands(donorCmn) }.getOrNull()
            throw Refused(if (split.isNullOrEmpty()) "splits nothing" else "splits ${split.keys.joinToString { bandName(it) }}, not both B28 and n28")
        }
        val donorRes = RfCardZlib.decompress(dats.first { it.name.endsWith("_res.dat") }.efs, 5)
        val baseRaw = RfCardZlib.decompress(baseCmn.efs, 5)
        val cmn = cmn(baseRaw, donorCmn, baseCmn.mbn[1].toInt() and 0xFF)
        res(RfCardZlib.decompress(baseRes.efs, 5), donorRes, cmn)
        val baseFields = CmnFields(baseRaw)
        val donorFields = CmnFields(donorCmn)
        val ports = PortMap(baseFields, donorFields)
        // A chain that does not read (0542 has four empty ones) is compared as it is.
        val donorPaths = pathKeys(donorFields) { raw -> if (runCatching { chainElements(raw) }.isFailure) raw else ports.raw(raw) }.toSet()
        Source(card, donor, cmn, donorRes, pathKeys(baseFields) { it }.count { it in donorPaths }, baseFields.paths.size)
    }

    /** Sub-band 0 path -> sub-band 1 path of the B28 / n28 paths a cmn splits; empty when it splits neither. */
    fun twinsOf(cmnRaw: ByteArray): Map<Int, Int> {
        val cmn = CmnFields(cmnRaw)
        return cmn.twins().filterKeys { path -> cmn.bands(path).any { (it.tech to it.band) in SUPPORTED } }
    }

    /** The B28 / n28 paths of a cmn -> the technologies ([LTE], [NR]) each serves the band on. */
    fun b28Paths(cmnRaw: ByteArray): Map<Int, Set<Int>> {
        val cmn = CmnFields(cmnRaw)
        return cmn.paths.associateWith { path -> cmn.bands(path).filter { (it.tech to it.band) in SUPPORTED }.map { it.tech }.toSet() }
            .filterValues { it.isNotEmpty() }
    }

    /** (technology, band) -> the sub-bands a cmn splits it into (fields 2.3 / 2.5); empty when it splits nothing. */
    fun splitBands(cmnRaw: ByteArray): Map<Pair<Int, Int>, List<Int>> = CmnFields(cmnRaw).splitBands()

    /** B28 / n28 by name; any other as the cmn numbers it ("LTE 40"), since how NR bands are numbered there is not known. */
    fun bandName(key: Pair<Int, Int>) = when (key) {
        LTE to 27 -> "B28"
        NR to 13 -> "n28"
        else -> (if (key.first == NR) "NR " else if (key.first == LTE) "LTE " else "tech ${key.first} ") + key.second
    }

    /** An EFS res ([RfCardMbn.toEfs] layout) with the twin records added, in the same layout. */
    fun resEfs(efsRes: ByteArray, donorResRaw: ByteArray, cmn: Cmn): ByteArray {
        val raw = RfCardZlib.decompress(efsRes, 5)
        if (u32le(efsRes, 1) != raw.size.toLong()) throw IllegalArgumentException("res size field does not match")
        return efsOf(res(raw, donorResRaw, cmn))
    }

    /** Raw bytes -> EFS DAT layout: `07 <raw_size:u32 LE> <zlib level 6>` (dat_to_efs.py of res_roundtrip.py build_dat). */
    fun efsOf(raw: ByteArray): ByteArray {
        val compressed = RfCardZlib.deflate(raw)
        val out = ByteArray(5 + compressed.size)
        out[0] = 0x07
        putU32le(out, 1, raw.size.toLong())
        System.arraycopy(compressed, 0, out, 5, compressed.size)
        return out
    }
}
