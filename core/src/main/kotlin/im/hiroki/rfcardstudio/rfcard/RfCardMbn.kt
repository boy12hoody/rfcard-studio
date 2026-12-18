package im.hiroki.rfcardstudio.rfcard

/**
 * RF card MBN files: the ELF32 container, the MCFG load segment inside it, and the Large-EFS items that carry a
 * card's res and cmn DATs. Ported from qcom-rfcard-efs-override (GPL-3.0): tools/res_roundtrip.py
 * ([mcfgSegment] ← mcfg_segment, [parseSegment] ← parse_segment, [buildDat] ← build_dat) and
 * tools/extract_rfcard.py ([rfcardDats] ← main, [toEfs] ← to_efs); [rebuildItem] ← rebuild_item and
 * [rebuildSegment] ← rebuild_segment came with the combo generator.
 *
 * A card's two DATs — `/rfc/XXXX_0_res.dat` (LTE CA combos, route tables) and `/rfc/XXXX_0_cmn.dat` (common data,
 * the RFFE device list) — are stored in the MBN as `07 <meta:1> <raw_size:u32 LE> <zlib>`. The modem's EFS loader
 * reads `07 <raw_size:u32 LE> <zlib>` instead: byte 1 is a per-card metadata byte the loader never reads, and
 * copying the MBN layout into EFS makes the modem misread the size and come up with no RF at all (the port's
 * docs/findings.md §2). [toEfs] drops that byte; [buildDat] puts it back.
 */
object RfCardMbn {

    /** MCFG item type of a Large-EFS item (res_roundtrip.py parse_segment: `if item_type == 27`). */
    const val LARGE_EFS = 27

    /** ELF e_ident EI_CLASS byte for 32-bit (res_roundtrip.py mcfg_segment: `header[0][4] != 1`). */
    private const val ELF_CLASS_32 = 1

    /** ELF program header type PT_LOAD (res_roundtrip.py mcfg_segment: `if p_type == 1`). */
    private const val PT_LOAD = 1L

    /** The DAT tag byte, first byte of every RF card DAT (extract_rfcard.py to_efs: `if dat[0] != 0x07`). */
    private const val DAT_TAG: Byte = 0x07

    private val ELF_MAGIC = byteArrayOf(0x7F, 0x45, 0x4C, 0x46)

    /** Whether [bytes] are a card file rather than a RES. */
    fun isMbn(bytes: ByteArray): Boolean = bytes.size >= 4 && bytes.copyOf(4).contentEquals(ELF_MAGIC)
    private val MCFG_MAGIC = byteArrayOf(0x4D, 0x43, 0x46, 0x47) // "MCFG", res_roundtrip.py parse_segment

    /** One parsed MCFG item (res_roundtrip.py parse_segment's item dicts). */
    class Item(
        val start: Int,
        val length: Int,
        val type: Int,
        /** The whole item, as it sits in the segment. */
        val raw: ByteArray,
        /** The EFS path of a Large-EFS item ("/rfc/0542_0_res.dat"); null for other item types. */
        val path: String?,
        /** Offset of the item's data within [raw]; Large-EFS items only. */
        val dataOffset: Int,
        /** The item's data; Large-EFS items only: a DAT in the MBN layout. */
        val data: ByteArray?,
    )

    /** A parsed MCFG segment (res_roundtrip.py parse_segment's return): header, items, trailer. */
    class Segment(
        /** segment[0 until 20 + versionSize): magic, item count and the version block. */
        val header: ByteArray,
        /** The segment's items; an MCFG segment holds `count` of them and the first is not stored, so this has count-1. */
        val items: List<Item>,
        /** The bytes after the last parsed item; a rebuild is header + items + trailer (res_roundtrip.py rebuild_segment). */
        val trailer: ByteArray,
    )

    /** One of a card's `/rfc/` DATs, in both layouts (extract_rfcard.py writes the EFS one). */
    class Dat(
        /** The EFS path inside the MBN, "/rfc/0542_0_res.dat". */
        val path: String,
        /** The file-name part of [path], "0542_0_res.dat". */
        val name: String,
        /** The DAT as stored in the MBN item: `07 <meta:1> <raw_size:u32> <zlib>`. */
        val mbn: ByteArray,
        /** The same DAT in the layout the modem reads from EFS: `07 <raw_size:u32> <zlib>` ([toEfs]). */
        val efs: ByteArray,
    )

    /**
     * The MCFG load segment of an ELF32 MBN (res_roundtrip.py mcfg_segment): the PT_LOAD program header whose file
     * data starts with "MCFG". The segment's file offset is not kept — nothing downstream uses it.
     */
    fun mcfgSegment(blob: ByteArray): ByteArray {
        if (blob.size < 52 || !startsWithMagic(blob, 0, ELF_MAGIC) ||
            blob[4].toInt() and 0xFF != ELF_CLASS_32
        ) {
            throw IllegalArgumentException("expected ELF32")
        }
        val phoff = u32le(blob, 28).toInt() // e_phoff (mcfg_segment: header[5])
        val phentsize = u16le(blob, 42) // e_phentsize (header[9])
        val phnum = u16le(blob, 44) // e_phnum (header[10])
        for (index in 0 until phnum) {
            val ph = phoff + index * phentsize
            if (ph < 0 || ph + 32 > blob.size) throw IllegalArgumentException("expected ELF32")
            val pType = u32le(blob, ph)
            val pOffset = u32le(blob, ph + 4).toInt()
            val pFilesz = u32le(blob, ph + 16)
            if (pType == PT_LOAD && startsWithMagic(blob, pOffset, MCFG_MAGIC)) {
                // Python slices blob[p_offset:p_offset + p_filesz], which clamps at the end of the file.
                val end = minOf(pOffset.toLong() + pFilesz, blob.size.toLong()).toInt()
                return blob.copyOfRange(pOffset, end)
            }
        }
        throw IllegalArgumentException("MCFG load segment not found")
    }

    /**
     * Split an MCFG segment into its header, its items and the trailer (res_roundtrip.py parse_segment). Each item
     * is `length:u32 type:u8 …`; a Large-EFS item (type [LARGE_EFS]) additionally carries a path and its data:
     * `magic:u16 (=1) path_len:u16 path data_type:u16 (=2) data_len:u32 data`.
     */
    fun parseSegment(segment: ByteArray): Segment {
        if (!startsWithMagic(segment, 0, MCFG_MAGIC)) throw IllegalArgumentException("invalid MCFG magic")
        if (segment.size < 20) throw IllegalArgumentException("invalid MCFG segment")
        val count = u32le(segment, 8) // item count; the first item is not stored (parse_segment)
        val versionSize = u16le(segment, 18) // size of the version block after the 20-byte segment header
        val headerEnd = minOf(20 + versionSize, segment.size)
        var pos = 20 + versionSize
        val items = mutableListOf<Item>()
        var parsed = 0L
        while (parsed < count - 1) {
            if (pos + 5 > segment.size) throw IllegalArgumentException("invalid MCFG item length")
            val length = u32le(segment, pos).toInt()
            val type = segment[pos + 4].toInt() and 0xFF
            if (length < 8 || pos.toLong() + length > segment.size) {
                throw IllegalArgumentException("invalid MCFG item length")
            }
            val raw = segment.copyOfRange(pos, pos + length)
            var path: String? = null
            var dataOffset = -1
            var data: ByteArray? = null
            if (type == LARGE_EFS) {
                if (u16le(raw, 8) != 1) throw IllegalArgumentException("invalid Large-EFS path header")
                val pathLen = u16le(raw, 10)
                val pathStart = 12
                // Python slices raw[path_start:path_start + path_len], which clamps at the end of the item.
                val pathBytes = raw.copyOfRange(pathStart, minOf(pathStart + pathLen, raw.size))
                val dataHeader = pathStart + pathLen
                if (dataHeader + 6 > raw.size) throw IllegalArgumentException("invalid Large-EFS data header")
                val dataType = u16le(raw, dataHeader)
                val dataLen = u32le(raw, dataHeader + 2)
                if (dataType != 2 || dataHeader.toLong() + 6 + dataLen != length.toLong()) {
                    throw IllegalArgumentException("invalid Large-EFS data header")
                }
                path = String(pathBytes, Charsets.UTF_8).trimEnd('\u0000') // parse_segment: rstrip(b"\0")
                dataOffset = dataHeader + 6
                data = raw.copyOfRange(dataOffset, raw.size)
            }
            items.add(Item(pos, length, type, raw, path, dataOffset, data))
            pos += length
            parsed++
        }
        return Segment(
            segment.copyOfRange(0, headerEnd),
            items,
            segment.copyOfRange(minOf(pos, segment.size), segment.size), // Python's segment[pos:] clamps
        )
    }

    /**
     * The card's `/rfc/` DATs out of an MBN (extract_rfcard.py main): the Large-EFS items whose path starts with
     * "/rfc/", in both layouts. Raises when the MBN carries none.
     */
    fun rfcardDats(blob: ByteArray): List<Dat> {
        val segment = parseSegment(mcfgSegment(blob))
        val dats = segment.items.mapNotNull { item ->
            val path = item.path
            if (item.type != LARGE_EFS || path == null || !path.startsWith("/rfc/")) return@mapNotNull null
            val mbn = requireNotNull(item.data) { "Large-EFS item $path lost its data" }
            Dat(path, path.substringAfterLast('/'), mbn, toEfs(mbn))
        }
        if (dats.isEmpty()) throw IllegalArgumentException("no /rfc/ Large-EFS items in MBN")
        return dats
    }

    /**
     * MBN DAT layout → EFS layout: drop byte 1, the metadata byte the EFS loader never reads (extract_rfcard.py
     * to_efs, dat_to_efs.py; the port's docs/findings.md §2). The zlib stream is kept as it is — no recompression.
     */
    fun toEfs(dat: ByteArray): ByteArray {
        if (dat.size < 6 || dat[0] != DAT_TAG) throw IllegalArgumentException("unexpected first byte")
        val out = ByteArray(dat.size - 1)
        out[0] = dat[0]
        System.arraycopy(dat, 2, out, 1, dat.size - 2)
        val size = u32le(out, 1) // raw_size, at EFS-layout offset 1
        val raw = RfCardZlib.decompress(out, 5)
        if (size != raw.size.toLong()) {
            throw IllegalArgumentException("size field does not match the decompressed data")
        }
        return out
    }

    /**
     * An item with its Large-EFS data replaced (res_roundtrip.py rebuild_item): the item length at offset 0 and
     * the data length just before the data are rewritten; [data] null keeps the item as it is.
     */
    fun rebuildItem(item: Item, data: ByteArray?): ByteArray {
        if (data == null) return item.raw
        if (item.type != LARGE_EFS) throw IllegalArgumentException("replacement is only implemented for Large-EFS items")
        val offset = item.dataOffset
        val raw = item.raw.copyOfRange(0, offset) + data
        putU32le(raw, 0, raw.size.toLong())
        putU32le(raw, offset - 4, data.size.toLong())
        return raw
    }

    /** header + items (with [replacements] by path) + trailer (res_roundtrip.py rebuild_segment). */
    fun rebuildSegment(segment: Segment, replacements: Map<String, ByteArray> = emptyMap()): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(segment.header)
        for (item in segment.items) out.write(rebuildItem(item, item.path?.let { replacements[it] }))
        out.write(segment.trailer)
        return out.toByteArray()
    }

    /**
     * Raw bytes → MBN DAT layout: `07 <meta:1> <raw_size:u32 LE> <zlib level 6>` (res_roundtrip.py build_dat).
     * Level 6 reproduces the stock MBN DATs byte for byte (res_roundtrip.py verify's zlib_exact).
     */
    fun buildDat(raw: ByteArray, metadataByte: Int): ByteArray {
        val compressed = RfCardZlib.deflate(raw)
        val out = ByteArray(6 + compressed.size)
        out[0] = DAT_TAG
        out[1] = metadataByte.toByte()
        putU32le(out, 2, raw.size.toLong())
        System.arraycopy(compressed, 0, out, 6, compressed.size)
        return out
    }
}
