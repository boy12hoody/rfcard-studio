package im.hiroki.rfcardstudio.nvbk

import im.hiroki.rfcardstudio.rfcard.putU16le
import im.hiroki.rfcardstudio.rfcard.putU32le
import im.hiroki.rfcardstudio.rfcard.u16le
import im.hiroki.rfcardstudio.rfcard.u32le
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * OPLUS NV backup images (`OEMNVBK`), the partitions oplusdycnvbk ("dynamic") and oplusstanvbk ("static") the modem
 * restores `/nv/item_files/rfnv` from at every start: a port of qcom-rfcard-efs-override tools/oem_nvbk_patch.py. The
 * format is the one documented by the public denysvitali/nvbk_parser (docs/format.md).
 *
 * A 512-byte header has the sub-file count at 0x0c and the descriptor table offset at 0x0d. Each 0x29-byte descriptor
 * is `<u32 record count><u16 start sector><u16 sectors><sha256:32><u8 RF id>`; the SHA-256 covers all of the sub-file's
 * sectors, zero padding included. A sub-file is a stream of records `<u32 total><kind><attr><rfid><flags><u16 item>…`.
 * Two item layouts are replaced here: 0xF3 (`<u16 item><u32 size><u32 size><data>`, 18-byte header) and 0x01
 * (`<u16 item><u16 size><data>`, 12-byte header). A replacement keeps every other record, the sector allocation and the
 * record counts, pads with zeros and writes the new SHA-256.
 */
object OemNvbk {
    private val MAGIC = "OEMNVBK\u0000".toByteArray(Charsets.ISO_8859_1)
    const val SECTOR = 512
    private const val DESC_SIZE = 0x29
    private val HEADERS = mapOf(0xF3 to 18, 0x01 to 12)

    class Record(val offset: Int, val total: Int, val kind: Int, val item: Int, val raw: ByteArray)

    class SubFile(
        val index: Int,
        /** Offset of its descriptor in the image. */
        val desc: Int,
        val count: Int,
        val start: Int,
        val sectors: Int,
        val rfid: Int,
        val records: List<Record>,
        /** All of its sectors. */
        val raw: ByteArray,
    ) {
        /** Bytes its records take of the sectors it has. */
        val used get() = records.sumOf { it.total }
        val begin get() = start * SECTOR
        val end get() = (start + sectors) * SECTOR
    }

    fun isImage(image: ByteArray) = image.size >= SECTOR && MAGIC.indices.all { image[it] == MAGIC[it] }

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun hex(data: ByteArray) = data.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun records(raw: ByteArray): List<Record> {
        val out = mutableListOf<Record>()
        var pos = 0
        while (pos + 8 <= raw.size && (pos until pos + 8).any { raw[it] != 0.toByte() }) {
            val total = u32le(raw, pos)
            if (total < 8 || pos + total > raw.size) throw IllegalArgumentException("invalid record at payload offset 0x${pos.toString(16)}")
            out += Record(pos, total.toInt(), raw[pos + 4].toInt() and 0xFF, u16le(raw, pos + 8), raw.copyOfRange(pos, pos + total.toInt()))
            pos += total.toInt()
        }
        if ((pos until raw.size).any { raw[it] != 0.toByte() }) {
            throw IllegalArgumentException("non-zero data after the last record at payload offset 0x${pos.toString(16)}")
        }
        return out
    }

    /** The sub-files of [image]; with [verify], each descriptor's SHA-256 must match its sectors. */
    fun subFiles(image: ByteArray, verify: Boolean = true): List<SubFile> {
        if (!isImage(image)) throw IllegalArgumentException("not an OEMNVBK image")
        val table = u32le(image, 0x0d).toInt()
        val out = mutableListOf<SubFile>()
        for (index in 0 until (image[0x0c].toInt() and 0xFF)) {
            val desc = table + index * DESC_SIZE
            val count = u32le(image, desc).toInt()
            val start = u16le(image, desc + 4)
            val sectors = u16le(image, desc + 6)
            val begin = start * SECTOR
            val end = (start + sectors) * SECTOR
            if (end > image.size) throw IllegalArgumentException("sub-file $index runs past the image")
            val raw = image.copyOfRange(begin, end)
            if (verify && !sha256(raw).contentEquals(image.copyOfRange(desc + 8, desc + 40))) {
                throw IllegalArgumentException("sub-file $index: descriptor SHA-256 does not match")
            }
            val recs = records(raw)
            if (recs.size != count) throw IllegalArgumentException("sub-file $index: descriptor says $count records, found ${recs.size}")
            out += SubFile(index, desc, count, start, sectors, image[desc + 0x28].toInt() and 0xFF, recs, raw)
        }
        return out
    }

    /**
     * The payload of an item record whose size fields both give its whole length; null for other kinds and, unless
     * [strict], for a record whose size fields say otherwise (dynamic's 29650 has (65536, 0): a piece of a larger
     * item, not a whole file). [strict] throws there instead.
     */
    fun itemData(record: Record, strict: Boolean = false): ByteArray? {
        val head = HEADERS[record.kind] ?: return null
        if (record.total < head) return null
        val data = record.raw.copyOfRange(head, record.raw.size)
        val sizes = if (record.kind == 0xF3) u32le(record.raw, 10) to u32le(record.raw, 14) else u16le(record.raw, 10).toLong().let { it to it }
        if (sizes != data.size.toLong() to data.size.toLong()) {
            if (!strict) return null
            throw IllegalArgumentException("item ${record.item}: size fields $sizes do not match the payload (${data.size})")
        }
        return data
    }

    /** An EFS file or item a path record (kind 0x02) restores; its content starts at [at] in the record. */
    class FileData(val path: String, val at: Int, val data: ByteArray)

    /** `<u32 total><tag><u16 1><u16 n><path, NUL included: n><u16 2><u16 1 + size><u8 attribute><content>`; null for anything else. */
    fun fileData(record: Record): FileData? {
        val raw = record.raw
        if (record.kind != 0x02 || raw.size < 12 || u16le(raw, 8) != 1) return null
        val n = u16le(raw, 10)
        val at = 12 + n + 5
        if (n < 2 || at > raw.size || raw[12 + n - 1] != 0.toByte()) return null
        if (u16le(raw, 12 + n) != 2 || 12 + n + 4 + u16le(raw, 14 + n) != raw.size) return null
        return FileData(String(raw, 12, n - 1, Charsets.ISO_8859_1), at, raw.copyOfRange(at, raw.size))
    }

    /**
     * [image] with the content of path records in sub-files of [rfids] replaced: [change] gives the new content for a
     * path and its content, of the same length, or null to leave it. Everything else stays where and as it is.
     */
    fun patchFiles(image: ByteArray, rfids: Set<Int>, change: (String, ByteArray) -> ByteArray?): ByteArray {
        val after = image.copyOf()
        val changed = mutableSetOf<Pair<Int, Int>>()
        for (sf in subFiles(image)) {
            if (sf.rfid !in rfids) continue
            val sectors = sf.raw.copyOf()
            for (rec in sf.records) {
                val file = fileData(rec) ?: continue
                val new = change(file.path, file.data) ?: continue
                if (new.size != file.data.size) throw IllegalArgumentException("${file.path}: ${new.size} bytes for ${file.data.size}")
                System.arraycopy(new, 0, sectors, rec.offset + file.at, new.size)
                changed += sf.index to rec.offset
            }
            System.arraycopy(sectors, 0, after, sf.begin, sectors.size)
            System.arraycopy(sha256(sectors), 0, after, sf.desc + 8, 32)
        }
        for ((old, new) in subFiles(image).zip(subFiles(after))) for ((a, b) in old.records.zip(new.records)) {
            if ((old.index to a.offset) !in changed && !a.raw.contentEquals(b.raw)) throw IllegalStateException("sub-file ${old.index}: unselected record changed")
        }
        return after
    }

    /** The RFNV calibration files (VTNV) the image restores in sub-files of [rfid] (all when null): item -> bytes. */
    fun rfnvItems(image: ByteArray, rfid: Int?): Map<Int, ByteArray> {
        val out = LinkedHashMap<Int, ByteArray>()
        for (sf in subFiles(image)) {
            if (rfid != null && sf.rfid != rfid) continue
            for (rec in sf.records) {
                val data = itemData(rec) ?: continue
                if (!RfnvTwinCal.isVtnv(data)) continue
                if (out.put(rec.item, data) != null) throw IllegalArgumentException("item ${rec.item} is in the image twice")
            }
        }
        return out
    }

    /** The RF ids of the image's sub-files, in order. */
    fun rfids(image: ByteArray): List<Int> = subFiles(image).map { it.rfid }

    /**
     * [image] with items replaced: [items] maps an item to (the bytes the image must hold now, the new bytes). Only
     * sub-files of [rfid] are touched (all when null); each item must be in exactly one record there. The result is
     * checked as [verify] does.
     */
    fun patch(image: ByteArray, items: Map<Int, Pair<ByteArray, ByteArray>>, rfid: Int? = null): ByteArray {
        val before = subFiles(image)
        val matches = items.keys.associateWith { mutableListOf<Int>() }
        for (sf in before) {
            if (rfid != null && sf.rfid != rfid) continue
            for (rec in sf.records) matches[rec.item]?.add(sf.index)
        }
        for ((item, found) in matches) if (found.size != 1) throw IllegalArgumentException("item $item: expected one record, found ${found.size}")

        val after = image.copyOf()
        for (sf in before) {
            if (rfid != null && sf.rfid != rfid) continue
            if (sf.records.none { it.item in items }) continue
            val rebuilt = ByteArrayOutputStream()
            for (rec in sf.records) {
                val change = items[rec.item]
                if (change == null) {
                    rebuilt.write(rec.raw)
                    continue
                }
                val head = HEADERS[rec.kind] ?: throw IllegalArgumentException("item ${rec.item}: record kind 0x${rec.kind.toString(16)} is not supported")
                val old = itemData(rec, strict = true)!!
                val (stock, replacement) = change
                if (!old.contentEquals(stock)) throw IllegalArgumentException("item ${rec.item}: record data does not match the stock file")
                val header = rec.raw.copyOfRange(0, head)
                putU32le(header, 0, (head + replacement.size).toLong())
                if (rec.kind == 0xF3) {
                    putU32le(header, 10, replacement.size.toLong())
                    putU32le(header, 14, replacement.size.toLong())
                } else {
                    if (replacement.size > 0xFFFF) throw IllegalArgumentException("item ${rec.item}: ${replacement.size} bytes do not fit a 0x01 record")
                    putU16le(header, 10, replacement.size)
                }
                rebuilt.write(header)
                rebuilt.write(replacement)
            }
            val body = rebuilt.toByteArray()
            if (body.size > sf.raw.size) throw IllegalArgumentException("sub-file ${sf.index}: no room, ${body.size} bytes in ${sf.raw.size}")
            val sectors = body.copyOf(sf.raw.size)
            System.arraycopy(sectors, 0, after, sf.begin, sectors.size)
            System.arraycopy(sha256(sectors), 0, after, sf.desc + 8, 32)
        }
        verify(image, after, items.mapValues { it.value.second }, rfid)
        return after
    }

    /** oem_nvbk_patch.py verify: layout unchanged, replacements read back, every other record unchanged. */
    fun verify(beforeImage: ByteArray, afterImage: ByteArray, replacements: Map<Int, ByteArray>, rfid: Int? = null) {
        val before = subFiles(beforeImage)
        val after = subFiles(afterImage)
        if (before.size != after.size) throw IllegalStateException("sub-file count changed")
        for ((old, new) in before.zip(after)) {
            if (old.desc != new.desc || old.count != new.count || old.start != new.start || old.sectors != new.sectors || old.rfid != new.rfid) {
                throw IllegalStateException("sub-file ${old.index}: layout changed")
            }
            if (old.records.size != new.records.size) throw IllegalStateException("sub-file ${old.index}: record count changed")
            for ((a, b) in old.records.zip(new.records)) {
                if (a.kind != b.kind || a.item != b.item) throw IllegalStateException("sub-file ${old.index}: record identity changed")
                val replacement = replacements[a.item]?.takeIf { rfid == null || old.rfid == rfid }
                if (replacement != null) {
                    if (!itemData(b, strict = true).contentEquals(replacement)) throw IllegalStateException("item ${a.item}: replacement did not read back")
                } else if (!a.raw.contentEquals(b.raw)) {
                    throw IllegalStateException("item ${a.item}: unselected record changed")
                }
            }
        }
        if (afterImage.size != beforeImage.size) throw IllegalStateException("image size changed")
    }
}
