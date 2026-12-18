package im.hiroki.rfcardstudio.rfcard

/**
 * How closely a card's RF front end matches the phone's: the RFFE device list in the card's cmn DAT against the
 * devices the modem found on the RFFE buses (`/rfc/rffe_scan/rffe_scan.dat`). A donor's routes are laid out for the
 * donor's own front end, so the closer it is to the phone's, the more those routes fit (qcom-rfcard-efs-override
 * README: 19 of the OnePlus 13's 21 devices match card 0552 exactly). Ported from that repo's tools/rffe_parse.py
 * (GPL-3.0): [parseCmn] ← parse_cmn, [parseScan] ← parse_scan, [validDevice] ← valid_device, [Device] ← device_key,
 * [summarize] ← summarize.
 */
object RfCardRffe {

    /**
     * One RFFE device as rffe_parse.py device_key compares it: type, bus, maker, product, revision, default and
     * assigned USID. Two devices match exactly when all seven agree.
     */
    data class Device(
        val type: Long,
        val bus: Long,
        val maker: Long,
        val product: Long,
        val revision: Long,
        val defaultUsid: Long,
        val assignedUsid: Long,
    ) {
        val id: Pair<Long, Long> get() = maker to product
    }

    /** The phone's scan: the RF card in its header and the devices found. */
    class Scan(val card: Long, val devices: List<Device>) {
        val ids: Set<Pair<Long, Long>> get() = devices.map { it.id }.toSet()
    }

    /** rffe_parse.py summarize's numbers for one card. */
    class Match(
        val card: String,
        val expectedDevices: Int,
        val matchedIds: Int,
        val missingIds: Int,
        val extraIds: Int,
        val exactDeviceMatches: Int,
        /** The card's list equals the scan's, device for device and in order. */
        val exactList: Boolean,
        /** The phone's devices, the denominator of "19/21". */
        val scanDevices: Int,
    )

    /** A real device: maker id 0x100..0x9FF (rffe_parse.py valid_device); empty slots and padding are not. */
    fun validDevice(maker: Long): Boolean = maker in 0x100 until 0xA00

    /**
     * Parses `/rfc/rffe_scan/rffe_scan.dat` (rffe_parse.py parse_scan): u32 words; header word 2 (offset 8) is words
     * per record, word 3 the RF card, word 4 the record count; records start at offset 28. Of each record: word 0
     * type, 3 bus, 4 maker, 5 product, 6 revision, 7 default USID, 9 assigned USID.
     */
    fun parseScan(blob: ByteArray): Scan {
        if (blob.size < 28) throw IllegalArgumentException("short rffe_scan.dat")
        val words = u32le(blob, 8)
        val card = u32le(blob, 12)
        val count = u32le(blob, 16)
        if (words < 11 || count !in 0..4096) throw IllegalArgumentException("unexpected rffe_scan.dat header")
        val devices = ArrayList<Device>()
        for (index in 0 until count.toInt()) {
            val at = 28L + index * words * 4
            if (at + 44 > blob.size) throw IllegalArgumentException("truncated rffe_scan.dat record")
            val w = LongArray(11) { u32le(blob, at.toInt() + it * 4) }
            if (!validDevice(w[4])) continue
            devices += Device(w[0], w[3], w[4], w[5], w[6], w[7], w[9])
        }
        return Scan(card, devices)
    }

    /**
     * The RFFE devices of a card's cmn DAT (rffe_parse.py parse_cmn): the decompressed protobuf's only field 1 holds
     * a message whose only field 1 is a table of 60-byte records (15 u32). Of each: word 0 low 16 bits type, 4 bus,
     * 6 maker, 7 product, 8 revision, 9 default USID, 11 assigned USID.
     */
    fun parseCmn(dat: ByteArray): List<Device> {
        val raw = decompressDat(dat)
        val blobs = fields(raw)[1].orEmpty().filter { it.first == 2 }
        if (blobs.size != 1) throw IllegalArgumentException("unexpected cmn outer structure")
        val tables = fields(blobs[0].second as ByteArray)[1].orEmpty().filter { it.first == 2 }.map { it.second as ByteArray }
        if (tables.size != 1 || tables[0].size % 60 != 0) throw IllegalArgumentException("unexpected RFFE table structure")
        val table = tables[0]
        val devices = ArrayList<Device>()
        for (index in 0 until table.size / 60) {
            val w = LongArray(15) { u32le(table, index * 60 + it * 4) }
            if (!validDevice(w[6])) continue
            devices += Device(w[0] and 0xFFFF, w[4], w[6], w[7], w[8], w[9], w[11])
        }
        return devices
    }

    /** The cmn DAT of a card's MBN (the Large-EFS item `/rfc/XXXX_0_cmn.dat`), in the MBN layout. */
    fun cmnOf(mbn: ByteArray): ByteArray =
        RfCardMbn.rfcardDats(mbn).firstOrNull { it.name.endsWith("_cmn.dat") }?.mbn
            ?: throw IllegalArgumentException("no _cmn.dat item in the MBN")

    /** rffe_parse.py summarize: a card's cmn devices against the phone's scan. */
    fun summarize(card: String, cmn: List<Device>, scan: Scan): Match {
        val actualIds = scan.ids
        val expectedIds = cmn.map { it.id }.toSet()
        val actual = scan.devices.toSet()
        return Match(
            card = card,
            expectedDevices = cmn.size,
            matchedIds = (actualIds intersect expectedIds).size,
            missingIds = (actualIds - expectedIds).size,
            extraIds = (expectedIds - actualIds).size,
            exactDeviceMatches = cmn.count { it in actual },
            exactList = cmn == scan.devices,
            scanDevices = scan.devices.size,
        )
    }

    /** [summarize] straight from a card's MBN. */
    fun match(card: String, mbn: ByteArray, scan: Scan): Match = summarize(card, parseCmn(cmnOf(mbn)), scan)

    /**
     * rffe_parse.py decompress_dat: tries the wrapper at offsets 0..31 — `<tag:1> <size:u32> <zlib>` from that
     * offset — and takes the first whose zlib stream inflates to the size it names. Handles both the MBN layout
     * (offset 1) and the EFS one (offset 0).
     */
    private fun decompressDat(dat: ByteArray): ByteArray {
        for (base in 0 until minOf(32, maxOf(0, dat.size - 5))) {
            val expected = u32le(dat, base + 1)
            val raw = runCatching { RfCardZlib.decompress(dat, base + 5) }.getOrNull() ?: continue
            if (raw.size.toLong() == expected) return raw
        }
        throw IllegalArgumentException("unknown DAT wrapper")
    }

    /**
     * rffe_parse.py protobuf_fields: field number → (wire, value) in order; values are Long for varints, bytes
     * otherwise. Unlike res_cht5cc.py's reader it refuses field 0 and reads varints of up to 70 bits (kept here
     * as their low 64).
     */
    private fun fields(data: ByteArray): Map<Int, List<Pair<Int, Any>>> {
        val result = LinkedHashMap<Int, MutableList<Pair<Int, Any>>>()
        var pos = 0
        fun varint(): Long {
            var value = 0L
            var shift = 0
            while (pos < data.size && shift < 70) {
                val byte = data[pos++].toInt() and 0xFF
                if (shift < 64) value = value or ((byte and 0x7F).toLong() shl shift)
                if (byte and 0x80 == 0) return value
                shift += 7
            }
            throw IllegalArgumentException("truncated protobuf varint")
        }
        fun take(size: Long, what: String): ByteArray {
            if (size < 0 || pos + size > data.size) throw IllegalArgumentException("truncated $what")
            return data.copyOfRange(pos, pos + size.toInt()).also { pos += size.toInt() }
        }
        while (pos < data.size) {
            val key = varint()
            val number = (key ushr 3).toInt()
            val wire = (key and 7).toInt()
            if (number == 0) throw IllegalArgumentException("invalid protobuf field zero")
            val value: Any = when (wire) {
                0 -> varint()
                1 -> take(8, "fixed64")
                2 -> take(varint(), "length-delimited field")
                5 -> take(4, "fixed32")
                else -> throw IllegalArgumentException("unsupported protobuf wire type $wire")
            }
            result.getOrPut(number) { mutableListOf() }.add(wire to value)
        }
        return result
    }
}
