package im.hiroki.rfcardstudio.nvbk

import im.hiroki.rfcardstudio.rfcard.u16le
import im.hiroki.rfcardstudio.rfcard.u32le
import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * Gives new sig_paths the RF calibration of the paths they were copied from: a port of qcom-rfcard-efs-override
 * tools/rfnv_twin_cal.py (docs/findings.md). A sig_path with no calibration crashes the modem as soon as it is tuned
 * ("Rx cal data is NULL for [ant_path|sig_path|rfm_dev]", 2026-12-16), so the twins [im.hiroki.rfcardstudio.rfcard.RfCardSubband]
 * adds need it, and the phone has none for them.
 *
 * A calibration file (`VTNV` 01 00 <u16 node count> <zlib>) holds a tree of nodes, each `<u16 type><u32 value><u16 id>
 * <u16 parent><u16 n>` and n attributes `<u16 key><u32 length><bytes>`; ids run 1..N in file order. Type 0x18 is a
 * sig_path, 0x16 a sub-band; leaves name data nodes through attribute 0x140, and the data starts at the one node of type
 * 2. For each (path, twin) every branch under a 0x18 node of path is copied with the value set to twin, its leaves
 * naming the same data; where such a branch has a 0x16 of 0 and none of 1, a copy with 1 is added too. The new nodes
 * go before the data root and the nodes after it are renumbered. No data node changes.
 */
object RfnvTwinCal {
    private val MAGIC = "VTNV".toByteArray(Charsets.ISO_8859_1)
    private const val SIG_PATH = 0x18
    private const val SUB_BAND = 0x16
    private const val TECHNOLOGY = 0x14
    private const val BAND = 0x15
    /** Technologies and B28 / n28 as the tree numbers them (the cmn counts from other bases). */
    const val TREE_LTE = 10
    const val TREE_NR = 18
    const val TREE_BAND_28 = 28
    private const val DATA_ROOT = 2
    private const val LEAF = 0x140

    class Node(val type: Int, val value: Long, val id: Int, val parent: Int, val attrs: List<Pair<Int, ByteArray>>) {
        fun with(value: Long = this.value, id: Int = this.id, parent: Int = this.parent) = Node(type, value, id, parent, attrs)

        fun same(other: Node) = type == other.type && value == other.value && parent == other.parent &&
            attrs.size == other.attrs.size && attrs.zip(other.attrs).all { (a, b) -> a.first == b.first && a.second.contentEquals(b.second) }
    }

    /** What was added for one (path, twin) in one file. */
    class Added(val path: Int, val twin: Int, val nodes: Int, val leaves: Int, val subBandOneAdded: Int)

    fun isVtnv(data: ByteArray) = data.size >= 8 && MAGIC.indices.all { data[it] == MAGIC[it] }

    private fun parse(raw: ByteArray): List<Node> {
        val nodes = mutableListOf<Node>()
        var pos = 0
        while (pos < raw.size) {
            val type = u16le(raw, pos)
            val value = u32le(raw, pos + 2)
            val id = u16le(raw, pos + 6)
            val parent = u16le(raw, pos + 8)
            val n = u16le(raw, pos + 10)
            pos += 12
            val attrs = mutableListOf<Pair<Int, ByteArray>>()
            repeat(n) {
                val key = u16le(raw, pos)
                val length = u32le(raw, pos + 2).toInt()
                pos += 6
                if (length < 0 || pos + length > raw.size) throw IllegalArgumentException("attribute runs past the node list")
                attrs += key to raw.copyOfRange(pos, pos + length)
                pos += length
            }
            nodes += Node(type, value, id, parent, attrs)
        }
        if (nodes.withIndex().any { (i, n) -> n.id != i + 1 }) throw IllegalArgumentException("node ids do not run 1..N in file order")
        return nodes
    }

    private fun serialize(nodes: List<Node>): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
        fun u32(v: Long) { for (i in 0 until 4) out.write(((v shr (8 * i)) and 0xFF).toInt()) }
        for (n in nodes) {
            u16(n.type); u32(n.value); u16(n.id); u16(n.parent); u16(n.attrs.size)
            for ((key, data) in n.attrs) {
                u16(key); u32(data.size.toLong()); out.write(data)
            }
        }
        return out.toByteArray()
    }

    /** The nodes of a calibration file; null when it is not a VTNV version 1 file. */
    fun read(data: ByteArray): List<Node>? {
        if (!isVtnv(data) || u16le(data, 4) != 1) return null
        val raw = inflate(data, 8)
        val nodes = parse(raw)
        if (u16le(data, 6) != nodes.size and 0xFFFF) throw IllegalArgumentException("header count does not match the nodes")
        if (!serialize(nodes).contentEquals(raw)) throw IllegalArgumentException("node layout does not round-trip")
        return nodes
    }

    /** sig_path -> the (technology, band) pairs it has calibration for: those above a leaf that names data. */
    fun pathBands(nodes: List<Node>): Map<Int, Set<Pair<Int, Int>>> {
        val byId = nodes.associateBy { it.id }
        val out = LinkedHashMap<Int, MutableSet<Pair<Int, Int>>>()
        for (leaf in nodes) {
            if (leaf.attrs.none { it.first == LEAF }) continue
            var path: Long? = null
            var tech: Long? = null
            var band: Long? = null
            var node: Node? = leaf
            while (node != null) {
                when (node.type) {
                    SIG_PATH -> path = node.value
                    TECHNOLOGY -> tech = tech ?: node.value
                    BAND -> band = band ?: node.value
                }
                node = byId[node.parent]?.takeIf { it.id < node!!.id }
            }
            if (path != null && tech != null && band != null) out.getOrPut(path.toInt()) { linkedSetOf() } += tech.toInt() to band.toInt()
        }
        return out
    }

    /** rfnv_twin_cal.py write_file: `VTNV` 01 00 <u16 count> and the nodes at zlib level 9. */
    fun write(nodes: List<Node>): ByteArray {
        val head = ByteArray(8)
        MAGIC.copyInto(head)
        head[4] = 1
        head[6] = (nodes.size and 0xFF).toByte()
        head[7] = ((nodes.size shr 8) and 0xFF).toByte()
        return head + deflate(serialize(nodes))
    }

    /** [nodes] with the twins' branches inserted before the data, and what was added; null when nothing was. */
    fun addTwins(nodes: List<Node>, twins: Map<Int, Int>): Pair<List<Node>, List<Added>>? {
        val byId = nodes.associateBy { it.id }
        val kids = LinkedHashMap<Int, MutableList<Int>>()
        for (n in nodes) kids.getOrPut(n.parent) { mutableListOf() } += n.id
        val dataAt = nodes.indexOfFirst { it.type == DATA_ROOT }
        if (dataAt < 0) throw IllegalArgumentException("no data root")
        if (nodes.subList(dataAt, nodes.size).any { it.type == SIG_PATH || it.type == SUB_BAND }) throw IllegalArgumentException("structure nodes after the data root")
        val new = mutableListOf<Node>()
        val added = mutableListOf<Added>()
        val source = HashMap<Int, Int>()
        var nextId = dataAt + 1 // ids run 1..N, so the data root's id is dataAt + 1

        fun copy(nid: Int, parent: Int, override: Long? = null): Node {
            val src = byId.getValue(nid)
            val node = Node(src.type, override ?: src.value, nextId, parent, src.attrs)
            nextId++
            new += node
            source[node.id] = nid
            for (k in kids[nid].orEmpty()) copy(k, node.id)
            return node
        }

        for (n in nodes.subList(0, dataAt)) {
            if (n.type != SIG_PATH || n.value > Int.MAX_VALUE || n.value.toInt() !in twins) continue
            val twin = twins.getValue(n.value.toInt())
            if (nodes.any { it.type == SIG_PATH && it.value == twin.toLong() && it.parent == n.parent }) {
                throw IllegalArgumentException("sig_path $twin already has calibration")
            }
            val start = new.size
            copy(n.id, n.parent, twin.toLong())
            // A 0x16 of 1 next to each 0x16 of 0 that has none.
            for (node in new.subList(start, new.size).toList()) {
                if (node.type != SUB_BAND || node.value != 0L) continue
                val siblings = new.subList(start, new.size).filter { it.parent == node.parent && it.type == SUB_BAND }
                if (siblings.any { it.value == 1L }) continue
                copy(source.getValue(node.id), node.parent, 1)
            }
            val branch = new.subList(start, new.size)
            added += Added(n.value.toInt(), twin, branch.size, branch.count { m -> m.attrs.any { it.first == LEAF } },
                branch.count { it.type == SUB_BAND && it.value == 1L })
        }
        if (new.isEmpty()) return null
        val shift = new.size
        val out = ArrayList<Node>(nodes.size + shift)
        out += nodes.subList(0, dataAt)
        out += new
        for (m in nodes.subList(dataAt, nodes.size)) {
            // a parent at or after the data root moved too
            out += m.with(id = m.id + shift, parent = if (m.parent > dataAt) m.parent + shift else m.parent)
        }
        check(nodes, out, twins)
        return out to added
    }

    /** rfnv_twin_cal.py check: every old node is still there with its parent; every leaf names data that exists. */
    private fun check(old: List<Node>, new: List<Node>, twins: Map<Int, Int>) {
        val dataAt = old.indexOfFirst { it.type == DATA_ROOT }
        val shift = new.size - old.size
        for (n in old) {
            val m = new[n.id - 1 + if (n.id > dataAt) shift else 0]
            val parent = n.parent + if (n.parent > dataAt) shift else 0
            if (!m.same(n.with(parent = parent))) throw IllegalStateException("node ${n.id} moved or changed")
        }
        val groups = HashMap<Int, MutableSet<Long>>()
        for (n in new) if (n.type == 4) for ((key, _) in n.attrs) groups.getOrPut(key) { mutableSetOf() } += n.value
        for (n in new) for ((key, data) in n.attrs) {
            if (key != LEAF) continue
            val k = u16le(data, 0)
            val i = u16le(data, 2).toLong()
            if (i !in groups[k].orEmpty()) throw IllegalStateException("leaf ${n.id} names missing data 0x${k.toString(16)}/$i")
        }
        if (new.none { it.type == SIG_PATH && it.value.toInt() in twins.values }) throw IllegalStateException("no twin sig_path")
    }

    /**
     * Each calibration file of [files] (item -> bytes) that holds one of the twins' source paths, with the twins'
     * calibration added: item -> new bytes. Files without such a path are left out. Each output reads back to the
     * nodes built.
     */
    fun build(files: Map<Int, ByteArray>, twins: Map<Int, Int>): Map<Int, ByteArray> {
        val out = LinkedHashMap<Int, ByteArray>()
        for ((item, data) in files) {
            val nodes = read(data) ?: continue
            val (new, _) = addTwins(nodes, twins) ?: continue
            val bytes = write(new)
            val back = read(bytes) ?: throw IllegalStateException("item $item: written file does not read")
            if (back.size != new.size || back.zip(new).any { (a, b) -> a.id != b.id || !a.same(b) }) {
                throw IllegalStateException("item $item: written file does not read back")
            }
            out[item] = bytes
        }
        return out
    }

    /** Python's `zlib.compress(data, 9)`. */
    private fun deflate(data: ByteArray): ByteArray {
        val deflater = Deflater(9)
        try {
            deflater.setInput(data)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n <= 0 && deflater.needsInput()) throw DataFormatException("deflater stalled")
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun inflate(data: ByteArray, offset: Int): ByteArray {
        val inflater = Inflater()
        try {
            inflater.setInput(data, offset, data.size - offset)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) throw DataFormatException("truncated zlib stream")
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            inflater.end()
        }
    }
}
