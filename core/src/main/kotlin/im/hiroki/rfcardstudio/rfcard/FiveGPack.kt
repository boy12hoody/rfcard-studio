package im.hiroki.rfcardstudio.rfcard

import java.io.ByteArrayOutputStream

/**
 * EN-DC and NR-CA combos of another phone's RF cards, with the routes they need, as a text file that
 * qcom-rfcard-efs-override tools/five_g_pack.py writes from the cards (its docstring has the format). The app carries
 * one ([ASSET]), so that phone's combos need no card files. [cards] gives each card as a RES with nothing but those
 * rows and combos, which [RfCardGenerator.generate] takes as a fiveGOnly card: the build comes out byte for byte as
 * with the card itself. Port of read_pack and minimal_res.
 */
class FiveGPack private constructor(
    /** The phone the cards are from. */
    val name: String,
    private val sections: Map<String, List<String>>,
) {
    /** The card ids, in order. */
    val ids: List<String> = sections.getValue("cards").map { it.substringBefore(' ') }

    /**
     * Whether a phone with [phoneCards] and the card RES [raw] can use these: not the phone they are from, which has the
     * cards themselves, and not one whose route descriptors have the other layout (SM8975), which no build can mix.
     */
    fun fits(phoneCards: Set<String>, raw: ByteArray): Boolean =
        ids.none { it in phoneCards } && routeNodeTables(raw).descriptors.firstOrNull()?.bytes?.size == RfDescriptor.LEGACY_SIZE

    /** Card id → its RES. */
    fun cards(): Map<String, ByteArray> {
        val descriptors = sections.getValue("descriptors").map { ByteKey(hex(it)) }
        val resources = sections.getValue("resources").map(::ints)
        val routes = sections.getValue("routes").map { line ->
            val (d, values) = line.split(' ')
            d.toInt() to if (values == "-") emptyList() else values.split('+').map(String::toInt)
        }
        val groups = sections.getValue("groups").map { ByteKey(hex(it)) }
        val properties = sections.getValue("properties").map { ByteKey(hex(it.take(8)) + ByteArray(6) + hex(it.drop(8))) }
        val rows = sections.getValue("rows").map(::ints)
        val combos = sections.getValue("combos").map { line -> line[0] to ints(line.substring(2)) }
        return sections.getValue("cards").associate { line ->
            val words = line.split(' ').filter { it.isNotEmpty() }
            val split = words.indexOf("combos")
            words[0] to Builder(descriptors, resources, routes, groups, properties)
                .build(unspan(words.subList(2, split)).map(rows::get), unspan(words.subList(split + 1, words.size)).map(combos::get))
        }
    }

    /** A table whose entries are numbered as they are first asked for. */
    private class Pool<T> {
        val items = LinkedHashMap<T, Int>()
        fun at(item: T): Int = items.getOrPut(item) { items.size }
    }

    private class Builder(
        private val descriptors: List<ByteKey>,
        private val resources: List<List<Int>>,
        private val routes: List<Pair<Int, List<Int>>>,
        private val groups: List<ByteKey>,
        private val properties: List<ByteKey>,
    ) {
        private val usedDescriptors = Pool<ByteKey>()
        private val mappings = Pool<Pair<Int, Int>>()
        private val lte = Pool<List<Int>>()
        private val nr = Pool<List<Int>>()
        private val pairs = Pool<List<Int>>()
        private val triples = Pool<List<Int>>()
        private val usedGroups = Pool<ByteKey>()

        private fun routeId(index: Int): Int {
            val (d, values) = routes[index]
            val descriptor = descriptors[d]
            val b = if (RfDescriptor.contiguousNr(descriptor.bytes)) {
                val lists = when (RfDescriptor.dlClass(descriptor.bytes)) {
                    3 -> pairs
                    4 -> triples
                    else -> null
                }
                if (lists == null || values.isEmpty()) NO_LIST else lists.at(values.map { nr.at(resources[it]) })
            } else {
                (if (RfDescriptor.tech(descriptor.bytes) == RfCardEndc.NR_TECH) nr else lte).at(resources[values[0]])
            }
            return mappings.at(usedDescriptors.at(descriptor) to b)
        }

        /** [rows] as field, terminator, routes; [combos] as kind to property, groups. */
        fun build(rows: List<List<Int>>, combos: List<Pair<Char, List<Int>>>): ByteArray {
            val tables = sortedMapOf<Int, ByteArrayOutputStream>()
            for (row in rows) tables.getOrPut(row[0]) { ByteArrayOutputStream() }.write(u16s(row.drop(2).map(::routeId) + row[1]))
            val field5 = message(
                lte.items.keys.map { 31 to nested(it) } + (32 to lte.items.size) +
                    tables.filterKeys { it < 61 }.map { it.key to it.value.toByteArray() } +
                    nr.items.keys.map { 61 to nested(it) } + (62 to nr.items.size) +
                    pairs.items.keys.map { 65 to message(listOf(1 to varints(it))) } +
                    triples.items.keys.map { 66 to message(listOf(1 to varints(it))) } +
                    tables.filterKeys { it > 61 }.map { it.key to it.value.toByteArray() },
            )
            val field6 = message(
                listOf(
                    1 to join(usedDescriptors.items.keys), 2 to usedDescriptors.items.size,
                    3 to u16s(mappings.items.keys.flatMap { listOf(it.first, it.second) }), 4 to mappings.items.size,
                ),
            )
            val rrc = sortedMapOf<Int, Any>()
            for ((kind, numbers) in listOf('e' to RfCardEndc.ENDC_RRC, 'n' to RfCardEndc.NRCA_RRC)) {
                val mine = combos.filter { it.first == kind }.map { it.second }
                if (mine.isEmpty()) continue
                val props = Pool<ByteKey>()
                val segments = sortedMapOf<Int, MutableList<List<Int>>>()
                val refs = ArrayList<Int>()
                for (combo in mine) {
                    val members = combo.drop(1).map { usedGroups.at(groups[it]) }
                    val segment = segments.getOrPut(members.size) { mutableListOf() }
                    segment.add(members)
                    refs.add(segment.size - 1)
                    refs.add(props.at(properties[combo[0]]))
                }
                val index = ArrayList<Int>()
                val offsets = (1..segments.lastKey()).map { n ->
                    val segment = segments[n] ?: return@map 0
                    index.size.also { segment.forEach(index::addAll) }
                }
                val (fRefs, fCount, fIndex, fOffsets, fProps) = numbers
                rrc[fRefs] = u16s(refs)
                rrc[fCount] = mine.size
                rrc[fIndex] = u16s(index)
                rrc[fOffsets] = varints(offsets)
                rrc[fProps] = join(props.items.keys)
            }
            rrc[1] = join(usedGroups.items.keys)
            return message(listOf(5 to field5, 6 to field6, 7 to message(rrc.map { it.key to it.value })))
        }
    }

    companion object {
        /** The POCO F8 Ultra / Redmi K90 Pro Max's 34 cards; qcom-rfcard-efs-override has the same file as data/myron-5g.txt. */
        const val ASSET = "myron-5g.txt"

        private const val MAGIC = "rfcard-5g 1"
        private val SECTIONS = setOf("descriptors", "resources", "routes", "groups", "properties", "rows", "combos", "cards")

        /** A contiguous route without a resource list: the index points past every list, as on the cards. */
        private const val NO_LIST = 0xFFFF

        fun parse(text: String): FiveGPack {
            val lines = text.lines()
            require(lines[0] == MAGIC) { "not a $MAGIC file" }
            val sections = SECTIONS.associateWith { ArrayList<String>() }
            var current: ArrayList<String>? = null
            var name = ""
            for (line in lines.drop(1)) when {
                line.isEmpty() -> Unit
                line.startsWith("[") -> current = requireNotNull(sections[line.trim('[', ']')]) { "unknown section $line" }
                current != null -> current.add(line)
                line.startsWith("name ") -> name = line.removePrefix("name ")
            }
            return FiveGPack(name, sections)
        }

        private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

        private fun ints(line: String): List<Int> = line.split(' ').map(String::toInt)

        private fun unspan(words: List<String>): List<Int> = words.flatMap { word ->
            val first = word.substringBefore('-').toInt()
            first..word.substringAfter('-').toInt()
        }

        private fun u16s(values: List<Int>): ByteArray = ByteArray(2 * values.size).also { out ->
            values.forEachIndexed { i, v -> putU16le(out, 2 * i, v) }
        }

        private fun join(parts: Collection<ByteKey>): ByteArray =
            ByteArrayOutputStream().also { out -> parts.forEach { out.write(it.bytes) } }.toByteArray()

        private fun varints(values: List<Int>): ByteArray =
            ByteArrayOutputStream().also { out -> values.forEach { out.write(encodeVarint(it.toLong())) } }.toByteArray()

        /** res_endc.py encode_resource. */
        private fun nested(values: List<Int>): ByteArray = message(listOf(1 to message(listOf(1 to varints(values)))))

        /** Protobuf fields in order: an Int as a varint, bytes as they are. */
        private fun message(fields: List<Pair<Int, Any>>): ByteArray {
            val out = ByteArrayOutputStream()
            for ((number, value) in fields) {
                if (value is Int) {
                    out.write(encodeVarint((number shl 3).toLong()))
                    out.write(encodeVarint(value.toLong()))
                } else {
                    val bytes = value as ByteArray
                    out.write(encodeVarint((number shl 3 or 2).toLong()))
                    out.write(encodeVarint(bytes.size.toLong()))
                    out.write(bytes)
                }
            }
            return out.toByteArray()
        }
    }
}
