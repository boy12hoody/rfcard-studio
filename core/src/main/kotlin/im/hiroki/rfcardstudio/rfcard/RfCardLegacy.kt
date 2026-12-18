package im.hiroki.rfcardstudio.rfcard

import java.security.MessageDigest

/**
 * SM8650 (OnePlus 12) RF cards: the older layout, before the cards became MCFG items with res.dat files under /rfc/. Each card
 * is an ELF32 Hexagon shared object, `modem_pr/so/<hwid>_<x>_<y>.mbn` in modem.img (PJD110: 34 of them), that the
 * modem asks the phone's TFTP server for as `/readonly/firmware/image/modem_pr/so/%lu_%lx_%lx.mbn`. Its LTE CA combos
 * are a C array of 50-byte records, its route descriptors a C array of 12-byte `bg_infos`, both found through the
 * dynamic symbol table. Ported from qcom-rfcard-efs-override (GPL-3.0) tools/legacy_lte_ca.py (commit 5ea4fd8), with
 * rf_descriptor.py's 12-byte fields and res_mbn_v7.py's hash segment.
 *
 * A build appends new arrays after the final LOAD segment's memory image (past its BSS), points the LTE descriptor,
 * the bg_infos table, the count symbol and both arrays' dynamic symbols at them, grows that segment, and rebuilds the
 * MBN v7 SHA-384 hash table. The OPLUS signature over that hash table is kept as it is, not made again: the result is
 * an offline image, and whether a modem loads it is not known.
 *
 * Where the Python tool raises on a donor component whose DL class/antenna pair it has no MIMO byte for (class B at
 * 8 antennas on the EU cards), this skips that record ([Status.UNSUPPORTED]) so «every combo» works; for every donor
 * the Python tool accepts, the output is byte for byte the same (RfCardLegacyTest, tools/verify/legacy_parity.py).
 */
object RfCardLegacy {

    const val RECORD_SIZE = 50
    const val BG_RECORD_SIZE = 12
    private const val COMPONENT_SIZE = 8
    private const val MAX_COMPONENTS = 6
    private const val DESCRIPTOR_SUFFIX = "_lte_combos_info_table_sub_cap_high"
    private const val ARRAY_SUFFIX = "_lte_info_per_band_sub_cap_high"
    private const val BG_TABLE_SUFFIX = "_bg_info_tbl_sub_cap_high"
    private const val BG_ARRAY_SUFFIX = "_bg_infos_sub_cap_high"
    private const val BG_COUNT_SUFFIX = "_bg_infos_sub_cap_high_num"
    private val LOWER_ANTENNAS = mapOf(3 to 2, 8 to 6)
    private val MIMO_BYTES = mapOf((1 to 2) to 0x12, (1 to 3) to 0x22, (3 to 6) to 0x12, (3 to 8) to 0x22)
    private val CLASS_CARRIERS = mapOf(1 to 1, 2 to 2, 3 to 2, 4 to 3, 5 to 4, 6 to 5)
    private const val PT_LOAD = 1L
    private const val PT_DYNAMIC = 2L
    private const val DT_NULL = 0L
    private const val DT_HASH = 4L
    private const val DT_STRTAB = 5L
    private const val DT_SYMTAB = 6L
    private const val DT_STRSZ = 10L
    private const val DT_SYMENT = 11L
    private const val DT_GNU_HASH = 0x6FFFFEF5L
    private const val PHDR_SIZE = 32
    private const val V7_HEADER_SIZE = 64
    private const val DIGEST_SIZE = 48
    private const val SEGMENT_TYPE_MASK = 0x07000000L
    private const val HASH_SEGMENT_TYPE = 0x02000000L

    /** The chip a card must name to be built (legacy_lte_ca.py merge_command). */
    const val CHIP = "sm8650"

    /** `<hwid>_<x>_<y>.mbn`, the name the modem asks TFTP for (`%lu_%lx_%lx.mbn`). */
    private val CARD_FILE = Regex("""(?:^|/)(\d+_[0-9a-fA-F]+_[0-9a-fA-F]+)\.mbn$""")

    /** "511_0_0" out of ".../modem_pr/so/511_0_0.mbn"; null for another name. */
    fun cardOf(path: String): String? = CARD_FILE.find(path.trim())?.groupValues?.get(1)

    /** The file the modem asks for when the RF scan names [hwid]: "511_0_0". */
    fun defaultCard(hwid: Long): String = "${hwid}_0_0"

    class Phdr(val index: Int, val headerOffset: Int, val values: LongArray) {
        val type get() = values[0]
        val offset get() = values[1]
        val vaddr get() = values[2]
        val filesz get() = values[4]
        val memsz get() = values[5]
        val flags get() = values[6]
    }

    class Symbol(val index: Int, val offset: Int, val name: String, val value: Long, val size: Long, val shndx: Int)

    /** A route signature: what a component needs of a descriptor (legacy_lte_ca.py component_route_signature). */
    data class Signature(val band: Int, val ul: Boolean, val mimo: Int, val ulBandwidth: Int, val dlBandwidth: Int)

    /** One parsed legacy card (legacy_lte_ca.py LegacyCard). Throws IllegalArgumentException on anything unexpected. */
    class Card(val blob: ByteArray) {
        val phdrs: List<Phdr>
        val loads: List<Phdr>
        val symbols: List<Symbol>
        val hashPhdr: Phdr
        val hashValues: LongArray
        val hashTableOffset: Int
        val descriptorSymbol: Symbol
        val arraySymbol: Symbol
        val descriptorOffset: Int
        val arrayVa: Long
        val arrayOffset: Int
        val records: List<ByteArray>
        val arrayReferences: List<Int>
        val name: String
        val bgTableSymbol: Symbol
        val bgArraySymbol: Symbol
        val bgCountSymbol: Symbol
        val bgTableOffset: Int
        val bgCountOffset: Int
        val bgArrayVa: Long
        val bgArrayOffset: Int
        val bgDescriptors: List<ByteArray>
        val bgReferences: List<Int>

        init {
            phdrs = parseElf32(blob)
            loads = phdrs.filter { it.type == PT_LOAD }
            require(loads.isNotEmpty()) { "ELF has no LOAD segments" }
            symbols = readDynamicSymbols()

            val hashes = phdrs.filter { it.type == 0L && it.flags and SEGMENT_TYPE_MASK == HASH_SEGMENT_TYPE }
            require(hashes.size == 1) { "expected one MBN hash segment, found ${hashes.size}" }
            hashPhdr = hashes[0]
            val hashOffset = hashPhdr.offset.toInt()
            require(hashOffset + V7_HEADER_SIZE <= blob.size) { "MBN hash segment is cut short" }
            hashValues = LongArray(16) { u32le(blob, hashOffset + it * 4) }
            require(hashValues[1] == 7L && hashValues[2] == 24L) { "unsupported MBN hash metadata" }
            require(hashValues[5] == phdrs.size.toLong() * DIGEST_SIZE) { "hash table does not match the program-header count" }
            hashTableOffset = (hashOffset + V7_HEADER_SIZE + hashValues[3] + hashValues[4]).toInt()
            require(hashTableOffset + phdrs.size * DIGEST_SIZE <= blob.size) { "MBN hash table is outside the file" }

            descriptorSymbol = oneSymbol(DESCRIPTOR_SUFFIX)
            arraySymbol = oneSymbol(ARRAY_SUFFIX)
            descriptorOffset = vaToOffset(descriptorSymbol.value, 8)
            val count = u16le(blob, descriptorOffset)
            arrayVa = u32le(blob, descriptorOffset + 4)
            require(arrayVa == arraySymbol.value) { "LTE descriptor and array symbol disagree" }
            require(arraySymbol.size == count.toLong() * RECORD_SIZE) { "LTE array symbol size does not match its count" }
            arrayOffset = vaToOffset(arrayVa, count.toLong() * RECORD_SIZE)
            records = List(count) { blob.copyOfRange(arrayOffset + it * RECORD_SIZE, arrayOffset + (it + 1) * RECORD_SIZE) }
            records.forEach(::validateRecord)
            arrayReferences = occurrences(blob, arrayVa)
            val expected = setOf(descriptorOffset + 4, arraySymbol.offset + 4)
            val missing = expected - arrayReferences.toSet()
            require(missing.isEmpty()) { "LTE array VA is missing references: " + missing.sorted().joinToString { "0x%X".format(it) } }
            name = descriptorSymbol.name.removeSuffix(DESCRIPTOR_SUFFIX)

            bgTableSymbol = oneSymbol(BG_TABLE_SUFFIX)
            bgArraySymbol = oneSymbol(BG_ARRAY_SUFFIX)
            bgCountSymbol = oneSymbol(BG_COUNT_SUFFIX)
            bgTableOffset = vaToOffset(bgTableSymbol.value, 8)
            bgCountOffset = vaToOffset(bgCountSymbol.value, 2)
            val bgCount = u32le(blob, bgTableOffset)
            bgArrayVa = u32le(blob, bgTableOffset + 4)
            require(bgArrayVa == bgArraySymbol.value) { "BG info table and array symbol disagree" }
            require(bgArraySymbol.size == bgCount * BG_RECORD_SIZE) { "BG info array size does not match its count" }
            require(u16le(blob, bgCountOffset).toLong() == bgCount) { "BG info count symbols disagree" }
            bgArrayOffset = vaToOffset(bgArrayVa, bgCount * BG_RECORD_SIZE)
            bgDescriptors = List(bgCount.toInt()) { blob.copyOfRange(bgArrayOffset + it * BG_RECORD_SIZE, bgArrayOffset + (it + 1) * BG_RECORD_SIZE) }
            bgReferences = occurrences(blob, bgArrayVa)
            require(setOf(bgTableOffset + 4, bgArraySymbol.offset + 4).all { it in bgReferences }) { "BG info array VA is missing references" }
        }

        val count get() = records.size
        val bgCount get() = bgDescriptors.size

        fun vaToOffset(va: Long, size: Long = 1): Int {
            for (p in loads) if (p.vaddr <= va && va + size <= p.vaddr + p.filesz) return (p.offset + va - p.vaddr).toInt()
            throw IllegalArgumentException("VA 0x%X (+0x%X) is not file-backed".format(va, size))
        }

        private fun dynamicTags(): Map<Long, Long> {
            val dynamic = phdrs.filter { it.type == PT_DYNAMIC }
            require(dynamic.size == 1) { "expected one DYNAMIC segment, found ${dynamic.size}" }
            val tags = HashMap<Long, Long>()
            val start = dynamic[0].offset.toInt()
            var pos = start
            while (pos < start + dynamic[0].filesz) {
                val tag = u32le(blob, pos)
                if (tag == DT_NULL) break
                tags[tag] = u32le(blob, pos + 4)
                pos += 8
            }
            return tags
        }

        private fun gnuSymbolCount(va: Long): Int {
            val offset = vaToOffset(va, 16)
            val nbuckets = u32le(blob, offset)
            val symoffset = u32le(blob, offset + 4)
            val bloom = u32le(blob, offset + 8)
            val buckets = vaToOffset(va + 16 + bloom * 4, nbuckets * 4)
            var count = symoffset
            for (i in 0 until nbuckets.toInt()) {
                val bucket = u32le(blob, buckets + i * 4)
                if (bucket == 0L) continue
                require(bucket >= symoffset) { "invalid GNU hash bucket" }
                var current = bucket
                while (true) {
                    val chainVa = va + 16 + bloom * 4 + nbuckets * 4 + (current - symoffset) * 4
                    val chain = u32le(blob, vaToOffset(chainVa, 4))
                    count = maxOf(count, current + 1)
                    if (chain and 1L != 0L) break
                    current++
                }
            }
            return count.toInt()
        }

        private fun readDynamicSymbols(): List<Symbol> {
            val tags = dynamicTags()
            require(listOf(DT_STRTAB, DT_SYMTAB, DT_STRSZ, DT_SYMENT).all { it in tags }) { "dynamic symbol table tags are incomplete" }
            require(tags[DT_SYMENT] == 16L) { "unexpected ELF32 symbol size" }
            val count = when {
                DT_HASH in tags -> u32le(blob, vaToOffset(tags.getValue(DT_HASH), 8) + 4).toInt()
                DT_GNU_HASH in tags -> gnuSymbolCount(tags.getValue(DT_GNU_HASH))
                else -> throw IllegalArgumentException("neither DT_HASH nor DT_GNU_HASH is present")
            }
            val strsz = tags.getValue(DT_STRSZ)
            val symtab = vaToOffset(tags.getValue(DT_SYMTAB), count * 16L)
            val strtab = vaToOffset(tags.getValue(DT_STRTAB), strsz)
            return List(count) { index ->
                val offset = symtab + index * 16
                val nameOffset = u32le(blob, offset)
                require(nameOffset < strsz) { "symbol name is outside the string table" }
                val start = strtab + nameOffset.toInt()
                var end = start
                while (end < strtab + strsz && blob[end] != 0.toByte()) end++
                require(end < strtab + strsz) { "unterminated symbol name" }
                Symbol(index, offset, String(blob, start, end - start, Charsets.US_ASCII), u32le(blob, offset + 4), u32le(blob, offset + 8), u16le(blob, offset + 14))
            }
        }

        private fun oneSymbol(suffix: String): Symbol {
            val matches = symbols.filter { it.name.endsWith(suffix) && "internal" !in it.name.lowercase() }
            require(matches.size == 1) { "expected one $suffix symbol, found ${matches.size}" }
            return matches[0]
        }

        /** Stored hash table entries equal the SHA-384 of every segment (zeros for the hash segment itself). */
        fun hashesValid(): Boolean {
            val expected = expectedHashes(blob, phdrs, hashPhdr.index)
            return expected.withIndex().all { (i, digest) ->
                blob.copyOfRange(hashTableOffset + i * DIGEST_SIZE, hashTableOffset + (i + 1) * DIGEST_SIZE).contentEquals(digest)
            }
        }

        /** The final LOAD segment, the one that ends the file: the new arrays go after its memory image. */
        fun finalLoad(): Phdr {
            val finals = loads.filter { it.offset + it.filesz == blob.size.toLong() }
            require(finals.size == 1) { "the final file range is not exactly one LOAD segment" }
            return finals[0]
        }

        /** legacy_lte_ca.py LegacyCard.rebuild: the card with [newRecords] and [newBg]; the card itself when nothing changed. */
        fun rebuild(newRecords: List<ByteArray>, newBg: List<ByteArray> = bgDescriptors): Rebuilt {
            val lteChanged = !sameList(newRecords, records)
            val bgChanged = !sameList(newBg, bgDescriptors)
            if (!lteChanged && !bgChanged) return Rebuilt(blob, null)
            require(newRecords.size in 1..0xFFFF && newBg.size in 1..0xFFFF) { "LTE CA and BG info counts must fit 16 bits" }
            newRecords.forEach(::validateRecord)
            require(newBg.all { it.size == BG_RECORD_SIZE }) { "BG info descriptor is not 12 bytes" }
            if (lteChanged) require(arrayReferences.filter { it % 4 == 0 }.toSet() == setOf(descriptorOffset + 4, arraySymbol.offset + 4)) {
                "cannot relocate an LTE array with unexpected aligned references"
            }
            if (bgChanged) require(bgReferences.filter { it % 4 == 0 }.toSet() == setOf(bgTableOffset + 4, bgArraySymbol.offset + 4)) {
                "cannot relocate a BG info array with unexpected aligned references"
            }
            val final = finalLoad()
            val values = final.values.copyOf()
            var cursor = values[2] + values[5]
            val memoryEnd = cursor
            var lte: Placed? = null
            var bg: Placed? = null
            if (lteChanged) {
                cursor = align8(cursor)
                lte = Placed(cursor, (values[1] + cursor - values[2]).toInt(), concat(newRecords))
                cursor += newRecords.size * RECORD_SIZE
            }
            if (bgChanged) {
                cursor = align8(cursor)
                bg = Placed(cursor, (values[1] + cursor - values[2]).toInt(), concat(newBg))
                cursor += newBg.size * BG_RECORD_SIZE
            }
            for ((kind, placed) in listOf("lte" to lte, "bg" to bg)) {
                placed ?: continue
                symbols.firstOrNull { it.shndx != 0 && it.size != 0L && placed.va < it.value + it.size && it.value < placed.va + placed.table.size }
                    ?.let { throw IllegalArgumentException("new $kind array overlaps ${it.name}") }
            }
            values[4] = cursor - values[2]
            values[5] = values[4]
            val end = (values[1] + values[4]).toInt()
            require(end >= blob.size) { "rebuilt card would be shorter than the original" }
            val out = blob.copyOf(end)
            lte?.let {
                require(it.offset >= blob.size) { "new LTE array starts inside the file" }
                it.table.copyInto(out, it.offset)
                putU16le(out, descriptorOffset, newRecords.size)
                putU32le(out, descriptorOffset + 4, it.va)
                putU32le(out, arraySymbol.offset + 4, it.va)
                putU32le(out, arraySymbol.offset + 8, it.table.size.toLong())
            }
            bg?.let {
                require(it.offset >= blob.size) { "new BG info array starts inside the file" }
                it.table.copyInto(out, it.offset)
                putU32le(out, bgTableOffset, newBg.size.toLong())
                putU32le(out, bgTableOffset + 4, it.va)
                putU16le(out, bgCountOffset, newBg.size)
                putU32le(out, bgArraySymbol.offset + 4, it.va)
                putU32le(out, bgArraySymbol.offset + 8, it.table.size.toLong())
            }
            for (i in 0 until 8) putU32le(out, final.headerOffset + i * 4, values[i])
            val newPhdrs = phdrs.map { if (it.index == final.index) Phdr(it.index, it.headerOffset, values) else it }
            expectedHashes(out, newPhdrs, hashPhdr.index).forEachIndexed { i, digest -> digest.copyInto(out, hashTableOffset + i * DIGEST_SIZE) }
            return Rebuilt(out, Layout(memoryEnd, lte, bg, values[4], final.index))
        }
    }

    class Placed(val va: Long, val offset: Int, val table: ByteArray)

    /** Where a rebuild put things. [memoryEnd] is the final LOAD segment's vaddr + memsz before it grew (end of its BSS). */
    class Layout(val memoryEnd: Long, val lte: Placed?, val bg: Placed?, val newSize: Long, val finalLoad: Int)

    class Rebuilt(val blob: ByteArray, val layout: Layout?)

    // --- records and descriptors ---------------------------------------------------------------------------------

    private fun component(record: ByteArray, index: Int): IntArray {
        val pos = 2 + index * COMPONENT_SIZE
        return intArrayOf(
            u16le(record, pos), record[pos + 2].toInt() and 0xFF, record[pos + 3].toInt() and 0xFF,
            record[pos + 4].toInt() and 0xFF, record[pos + 5].toInt() and 0xFF, record[pos + 6].toInt() and 0xFF,
        )
    }

    /** legacy_lte_ca.py validate_record. */
    fun validateRecord(record: ByteArray) {
        require(record.size == RECORD_SIZE) { "LTE CA record is not 50 bytes" }
        var empty = false
        var populated = 0
        for (index in 0 until MAX_COMPONENTS) {
            val pos = 2 + index * COMPONENT_SIZE
            val (band, dlClass, dlAnt, ulClass, ulAnt, ulQam) = component(record, index).toList()
            if (band == 0) {
                require((pos until pos + COMPONENT_SIZE).all { record[it] == 0.toByte() }) { "nonzero padding in an empty LTE component" }
                empty = true
                continue
            }
            require(!empty) { "LTE components after an empty component" }
            require(band in 1..511 && dlClass in 1..26 && ulClass <= 26 && dlAnt <= 127 && ulAnt <= 31 && ulQam <= 15 && record[pos + 7] == 0.toByte()) {
                "invalid LTE component at index $index"
            }
            populated++
        }
        require(populated in 1..MAX_COMPONENTS) { "LTE CA record has no components" }
    }

    private operator fun <T> List<T>.component6(): T = this[5]

    /** "7A-3A-1A" (res_cht5cc.py simple_lte(lte_expression(record))): band and DL class of each component, in order. */
    fun key(record: ByteArray): String = (0 until MAX_COMPONENTS).map { component(record, it) }.filter { it[0] != 0 }
        .joinToString("-") { "${it[0]}${'@' + it[1]}" }

    /** "B7A[2];A[1]+B3A[3]+…" (res_cht5cc.py lte_expression). */
    fun expression(record: ByteArray): String = (0 until MAX_COMPONENTS).map { component(record, it) }.filter { it[0] != 0 }
        .joinToString("+") { c -> "B${c[0]}${'@' + c[1]}[${c[2]}]" + if (c[3] != 0) ";${'@' + c[3]}[${c[4]}]" else "" }

    /** "B7A-3A-1A" style target → "7A-3A-1A" (legacy_lte_ca.py normalize_target). */
    fun normalizeTarget(text: String): String {
        val upper = text.uppercase()
        require(Regex("""(?:B?\d+[A-Z][-+ ]*)+""").matches(upper)) { "invalid LTE CA target: $text" }
        return Regex("""B?(\d+[A-Z])""").findAll(upper).joinToString("-") { it.groupValues[1] }
    }

    private fun componentSignature(c: IntArray): Signature? {
        val (band, dlClass, dlAnt, ulClass) = c.toList()
        val mimo = MIMO_BYTES[dlClass to dlAnt] ?: return null
        val dlCarriers = CLASS_CARRIERS[dlClass] ?: return null
        val ulCarriers = if (ulClass != 0) CLASS_CARRIERS[ulClass] ?: return null else 0
        return Signature(band, ulClass > 0, mimo, ulCarriers * 200, dlCarriers * 200)
    }

    private fun dCode(d: ByteArray) = u16le(d, 0)
    private fun dBand(d: ByteArray) = dCode(d) / 4
    private fun dHasUl(d: ByteArray) = dCode(d) % 4 == 2
    private fun dTech(d: ByteArray) = d[2].toInt() and 0x0F
    private fun dRx(d: ByteArray) = 2 * ((d[2].toInt() and 0xFF) shr 4)
    private fun dUlBw(d: ByteArray) = u16le(d, 6)
    private fun dDlBw(d: ByteArray) = u16le(d, 8)
    private fun dDlClass(d: ByteArray) = d[11].toInt() and 0xFF

    private fun descriptorSignature(d: ByteArray): Signature? =
        if (dCode(d) % 4 !in setOf(0, 2)) null else Signature(dBand(d), dHasUl(d), d[2].toInt() and 0xFF, dUlBw(d), dDlBw(d))

    /** Signature → descriptors that give it, in table order (legacy_lte_ca.py descriptor_index). */
    fun descriptorIndex(descriptors: List<ByteArray>): Map<Signature, List<ByteArray>> {
        val out = LinkedHashMap<Signature, MutableList<ByteArray>>()
        for (d in descriptors) descriptorSignature(d)?.let { out.getOrPut(it) { mutableListOf() }.add(d) }
        return out
    }

    /** legacy_lte_ca.py descriptor_can_be_expressed: the base has a descriptor of the same band, RX, bandwidths and class. */
    private fun canBeExpressed(base: List<ByteArray>, donor: ByteArray): Boolean {
        if (dCode(donor) % 4 !in setOf(0, 2)) return false
        return base.any { b ->
            dBand(b) == dBand(donor) && dTech(b) == 2 && dTech(donor) == 2 && dRx(b) == dRx(donor) &&
                dDlBw(b) == dDlBw(donor) && dDlClass(b) == dDlClass(donor) &&
                (!dHasUl(donor) || dHasUl(b)) && (!dHasUl(donor) || dUlBw(b) == dUlBw(donor))
        }
    }

    /** (UL class, UL antennas) → the one UL QAM index a card uses for it (legacy_lte_ca.py qam_indexes). */
    private fun qamIndexes(records: List<ByteArray>): Map<Pair<Int, Int>, Int> {
        val seen = HashMap<Pair<Int, Int>, MutableSet<Int>>()
        for (r in records) for (i in 0 until MAX_COMPONENTS) {
            val c = component(r, i)
            if (c[0] != 0 && c[3] != 0) seen.getOrPut(c[3] to c[4]) { mutableSetOf() }.add(c[5])
        }
        return seen.filterValues { it.size == 1 }.mapValues { it.value.single() }
    }

    // --- merging -------------------------------------------------------------------------------------------------

    enum class Status { ADDED, NO_DONOR_DESCRIPTOR, BASE_LACKS_RESOURCE, UNSUPPORTED, DUPLICATE }

    /** What became of one donor record (legacy_lte_ca.py plan_resources rows). */
    class Row(val donor: String, val key: String, val status: Status, val loweredBands: List<Int>, val descriptorsAdded: Int, val band: Int?)

    class Check(val name: String, val passed: Boolean, val detail: String = "")

    class Build(
        val baseCard: String,
        val baseName: String,
        /** The donors used, in order; a rejected one is in [rejectedDonors]. */
        val donors: List<String>,
        val rejectedDonors: Map<String, String>,
        val rows: List<Row>,
        val lteBefore: Int,
        val lteAfter: Int,
        val bgBefore: Int,
        val bgAfter: Int,
        /** The new card; null when nothing was added or the build failed ([rejection]). */
        val output: ByteArray?,
        val layout: Layout?,
        val checks: List<Check>,
        val rejection: String?,
    ) {
        val accepted get() = output != null && rejection == null && checks.all { it.passed }
        val added get() = rows.count { it.status == Status.ADDED }
        val addedKeys get() = rows.filter { it.status == Status.ADDED }.map { it.key }
        val skipped get() = rows.count { it.status != Status.ADDED && it.status != Status.DUPLICATE }
        val outputSha256 get() = output?.let(::sha256Hex)
    }

    /**
     * [base] with the LTE CA records of [donors] (card id → card) it lacks, in donor order: with [targets] only those
     * keys (donor band order, "7A-3A-1A"), else every record the base lacks byte for byte (`--all-missing`). One donor
     * gives what legacy_lte_ca.py merge gives; a later donor reuses the descriptors an earlier one added. A donor whose
     * UL QAM indexes conflict with the base's, or that does not name [CHIP], is left out. The result is read back and
     * checked ([verify]).
     */
    fun merge(baseCard: String, base: Card, donors: List<Pair<String, Card>>, targets: List<String>?, lowerMimo: Boolean): Build {
        fun failed(reason: String, rejected: Map<String, String> = emptyMap()) =
            Build(baseCard, base.name, emptyList(), rejected, emptyList(), base.count, base.count, base.bgCount, base.bgCount, null, null, emptyList(), reason)
        if (CHIP !in base.name.lowercase()) return failed("base card ${base.name} is not an $CHIP card")
        val noop = base.rebuild(base.records).blob.contentEquals(base.blob)
        if (!noop) return failed("original card round trip failed")
        val baseQam = qamIndexes(base.records)
        val rejected = LinkedHashMap<String, String>()
        val used = mutableListOf<String>()
        val taken = HashSet<String>(base.records.map(::latin1))
        val accepted = mutableListOf<ByteArray>()
        val acceptedKeys = HashSet<String>()
        val baseRecordKeys = base.records.map(::latin1).toHashSet()
        val known = HashSet<String>(base.bgDescriptors.map(::latin1))
        val extra = mutableListOf<ByteArray>()
        val index = descriptorIndex(base.bgDescriptors).toMutableMap()
        val rows = mutableListOf<Row>()
        val wanted = targets?.map(::normalizeTarget)
        for ((id, donor) in donors) {
            if (CHIP !in donor.name.lowercase()) { rejected[id] = "not an $CHIP card"; continue }
            val donorQam = qamIndexes(donor.records)
            val conflict = baseQam.keys.intersect(donorQam.keys).filter { baseQam[it] != donorQam[it] }
            if (conflict.isNotEmpty()) { rejected[id] = "UL QAM indexes conflict: $conflict"; continue }
            val selected = mutableListOf<ByteArray>()
            if (wanted == null) {
                for (r in donor.records) if (taken.add(latin1(r))) selected += r
            } else {
                for (target in wanted) for (r in donor.records) if (key(r) == target && taken.add(latin1(r))) selected += r
            }
            used += id
            val donorIndex = descriptorIndex(donor.bgDescriptors)
            for (original in selected) {
                val record = original.copyOf()
                val lowered = mutableListOf<Int>()
                val needed = mutableListOf<ByteArray>()
                var problem: Status? = null
                var problemBand: Int? = null
                for (i in 0 until MAX_COMPONENTS) {
                    var c = component(record, i)
                    if (c[0] == 0) continue
                    var signature = componentSignature(c)
                    if (signature == null) { problem = Status.UNSUPPORTED; problemBand = c[0]; break }
                    if (signature in index) continue
                    if (lowerMimo && c[2] in LOWER_ANTENNAS) {
                        record[2 + i * COMPONENT_SIZE + 3] = LOWER_ANTENNAS.getValue(c[2]).toByte()
                        c = component(record, i)
                        signature = componentSignature(c)
                        lowered += c[0]
                        if (signature == null) { problem = Status.UNSUPPORTED; problemBand = c[0]; break }
                    }
                    if (signature in index) continue
                    val descriptor = donorIndex[signature]?.first()
                    if (descriptor == null) { problem = Status.NO_DONOR_DESCRIPTOR; problemBand = c[0]; break }
                    if (!canBeExpressed(base.bgDescriptors, descriptor)) { problem = Status.BASE_LACKS_RESOURCE; problemBand = c[0]; break }
                    needed += descriptor
                }
                if (problem != null) { rows += Row(id, key(original), problem, lowered, 0, problemBand); continue }
                var added = 0
                for (d in needed) if (known.add(latin1(d))) {
                    extra += d
                    descriptorSignature(d)?.let { signature -> index[signature] = index[signature].orEmpty() + d }
                    added++
                }
                val text = latin1(record)
                if (text in baseRecordKeys || !acceptedKeys.add(text)) { rows += Row(id, key(original), Status.DUPLICATE, lowered, 0, null); continue }
                accepted += record
                rows += Row(id, key(original), Status.ADDED, lowered, added, null)
            }
        }
        if (accepted.isEmpty()) {
            return Build(baseCard, base.name, used, rejected, rows, base.count, base.count, base.bgCount, base.bgCount, null, null, emptyList(), "nothing to build")
        }
        val finalRecords = base.records + accepted
        val finalBg = base.bgDescriptors + extra
        val rebuilt = try {
            base.rebuild(finalRecords, finalBg)
        } catch (e: IllegalArgumentException) {
            return Build(baseCard, base.name, used, rejected, rows, base.count, base.count, base.bgCount, base.bgCount, null, null, emptyList(), e.message)
        }
        val checks = listOf(Check("noop", noop, "original rebuilt byte for byte")) + verify(base, rebuilt, finalRecords, finalBg, accepted)
        return Build(
            baseCard, base.name, used, rejected, rows, base.count, finalRecords.size, base.bgCount, finalBg.size,
            rebuilt.blob, rebuilt.layout, checks, checks.firstOrNull { !it.passed }?.let { "check ${it.name} failed: ${it.detail}" },
        )
    }

    /**
     * Independent checks of a rebuilt card against its base: it parses again with the arrays expected, its hashes
     * match, every byte of the original outside the fields a rebuild writes is unchanged (signature and certificates
     * included), the new arrays sit past the old BSS, apart, 8-aligned and inside the grown segment with zeros
     * between, no other sized symbol overlaps them, the symbol table is otherwise the same, and every component of an
     * added record finds a route descriptor in the new bg_infos.
     */
    fun verify(base: Card, rebuilt: Rebuilt, records: List<ByteArray>, bg: List<ByteArray>, added: List<ByteArray>): List<Check> {
        val checks = mutableListOf<Check>()
        val out = rebuilt.blob
        val layout = rebuilt.layout ?: return listOf(Check("changed", false, "the rebuild changed nothing"))
        val card = try {
            Card(out)
        } catch (e: IllegalArgumentException) {
            return listOf(Check("parse", false, e.message.orEmpty()))
        }
        checks += Check("parse", true, "${card.name}, ${out.size} B")
        checks += Check("records", sameList(card.records, records), "LTE CA ${card.count}, expected ${records.size}")
        checks += Check("bg_infos", sameList(card.bgDescriptors, bg), "bg_infos ${card.bgCount}, expected ${bg.size}")
        checks += Check("hashes", card.hashesValid(), "SHA-384 of ${card.phdrs.size} segments")

        // Bytes of the original a rebuild may change.
        val allowed = BooleanArray(base.blob.size)
        fun allow(from: Int, size: Int) { for (i in from until from + size) if (i in allowed.indices) allowed[i] = true }
        allow(base.descriptorOffset, 2); allow(base.descriptorOffset + 4, 4)
        allow(base.arraySymbol.offset + 4, 8)
        allow(base.bgTableOffset, 8); allow(base.bgCountOffset, 2)
        allow(base.bgArraySymbol.offset + 4, 8)
        allow(base.phdrs[layout.finalLoad].headerOffset, PHDR_SIZE)
        allow(base.hashTableOffset, base.phdrs.size * DIGEST_SIZE)
        val changed = base.blob.indices.filter { !allowed[it] && base.blob[it] != out[it] }
        checks += Check("untouched", changed.isEmpty(), if (changed.isEmpty()) "outside the patched fields every original byte is the same" else "changed at " + changed.take(8).joinToString { "0x%X".format(it) })
        val hashStart = base.hashPhdr.offset.toInt()
        val signatureSame = (hashStart until hashStart + base.hashPhdr.filesz.toInt()).all { allowed[it] || base.blob[it] == out[it] }
        checks += Check("signature", signatureSame, "signature and certificate chain kept (not made again)")

        val placed = listOfNotNull(layout.lte, layout.bg).sortedBy { it.va }
        val final = card.phdrs[layout.finalLoad]
        var problems = mutableListOf<String>()
        for (p in placed) {
            if (p.va < layout.memoryEnd) problems += "array at 0x%X is inside the old memory image (ends 0x%X)".format(p.va, layout.memoryEnd)
            if (p.va % 8 != 0L) problems += "array at 0x%X is not 8-aligned".format(p.va)
            if (p.va + p.table.size > final.vaddr + final.filesz) problems += "array at 0x%X runs past the segment".format(p.va)
        }
        if (placed.size == 2 && placed[0].va + placed[0].table.size > placed[1].va) problems += "the two new arrays overlap"
        if (final.filesz != final.memsz) problems += "final segment filesz ${final.filesz} != memsz ${final.memsz}"
        // Zeros from the old end of file up to the first array and between arrays.
        var cursor = base.blob.size
        for (p in placed.sortedBy { it.offset }) {
            if ((cursor until p.offset).any { out[it] != 0.toByte() }) problems += "padding before 0x%X is not zero".format(p.offset)
            if (!out.copyOfRange(p.offset, p.offset + p.table.size).contentEquals(p.table)) problems += "array at 0x%X differs".format(p.offset)
            cursor = p.offset + p.table.size
        }
        if (cursor != out.size) problems += "file does not end with the last array"
        checks += Check("layout", problems.isEmpty(), problems.joinToString("; ").ifEmpty {
            "past the BSS end 0x%X: ".format(layout.memoryEnd) + placed.joinToString { "0x%X+%d".format(it.va, it.table.size) }
        })

        problems = mutableListOf()
        val moved = setOf(base.arraySymbol.index, base.bgArraySymbol.index)
        if (card.symbols.size != base.symbols.size) problems += "symbol count ${card.symbols.size} != ${base.symbols.size}"
        for ((a, b) in base.symbols.zip(card.symbols)) {
            if (a.name != b.name) problems += "symbol ${a.index} renamed"
            if (a.index !in moved && (a.value != b.value || a.size != b.size)) problems += "${a.name} moved"
        }
        for (p in placed) card.symbols.filter { it.index !in moved && it.shndx != 0 && it.size != 0L && p.va < it.value + it.size && it.value < p.va + p.table.size }
            .forEach { problems += "${it.name} overlaps the array at 0x%X".format(p.va) }
        if (card.arraySymbol.value != card.arrayVa || card.arraySymbol.size != card.count.toLong() * RECORD_SIZE) problems += "LTE array symbol does not match the table"
        if (card.bgArraySymbol.value != card.bgArrayVa || card.bgArraySymbol.size != card.bgCount.toLong() * BG_RECORD_SIZE) problems += "bg_infos symbol does not match the table"
        if (card.symbols.groupBy { it.name }.any { it.key.isNotEmpty() && it.value.size > 1 }) problems += "duplicate symbol names"
        checks += Check("symbols", problems.isEmpty(), problems.joinToString("; ").ifEmpty { "${card.symbols.size} dynamic symbols, none overlaps the new arrays" })

        val index = descriptorIndex(card.bgDescriptors)
        val unrouted = added.filter { r -> (0 until MAX_COMPONENTS).map { component(r, it) }.any { it[0] != 0 && componentSignature(it)?.let { s -> s in index } != true } }
        checks += Check("descriptors", unrouted.isEmpty(), if (unrouted.isEmpty()) "every component of the ${added.size} added records has a descriptor" else "no descriptor for " + unrouted.take(5).joinToString { key(it) })
        return checks
    }

    // --- donors --------------------------------------------------------------------------------------------------

    class Choice(
        val best: Build?,
        /** Every single-donor build, accepted ones first by how much they add, then the rest by card. */
        val ranked: List<Build>,
        /** All accepted donors at once, in [ranked] order; null with fewer than two. */
        val merged: Build?,
        /** Card files that did not parse as SM8650 legacy cards, with why. */
        val unreadable: Map<String, String>,
    )

    const val MERGED = "merged"

    /** Tries every other card (id → MBN bytes) as donor of [baseCard], like [RfCardDonor.choose] does for /rfc/ cards. */
    fun choose(baseCard: String, cards: Map<String, ByteArray>, lowerMimo: Boolean): Choice {
        val unreadable = LinkedHashMap<String, String>()
        val parsed = LinkedHashMap<String, Card>()
        for ((id, bytes) in cards.toSortedMap()) {
            try { parsed[id] = Card(bytes) } catch (e: IllegalArgumentException) { unreadable[id] = e.message.orEmpty() }
        }
        val base = parsed[baseCard] ?: throw IllegalArgumentException("card $baseCard: " + (unreadable[baseCard] ?: "no such card"))
        val singles = parsed.filterKeys { it != baseCard }.map { (id, donor) -> merge(baseCard, base, listOf(id to donor), null, lowerMimo) to id }
        val accepted = singles.filter { it.first.accepted }.sortedWith(
            compareBy<Pair<Build, String>>({ -it.first.added }, { it.first.bgAfter - it.first.bgBefore }, { it.second }),
        )
        val rest = singles.filter { !it.first.accepted }.sortedBy { it.second }
        val ranked = (accepted + rest).map { it.first }
        val merged = if (accepted.size >= 2) merge(baseCard, base, accepted.map { it.second to parsed.getValue(it.second) }, null, lowerMimo) else null
        return Choice(accepted.firstOrNull()?.first, ranked, merged, unreadable)
    }

    // --- helpers -------------------------------------------------------------------------------------------------

    private fun parseElf32(blob: ByteArray): List<Phdr> {
        require(blob.size >= 52 && blob[0] == 0x7F.toByte() && blob[1] == 'E'.code.toByte() && blob[2] == 'L'.code.toByte() &&
            blob[3] == 'F'.code.toByte() && blob[4] == 1.toByte() && blob[5] == 1.toByte()) { "expected little-endian ELF32" }
        val phoff = u32le(blob, 28).toInt()
        require(u16le(blob, 42) == PHDR_SIZE) { "unexpected ELF32 program-header size" }
        val phnum = u16le(blob, 44)
        return List(phnum) { index ->
            val offset = phoff + index * PHDR_SIZE
            require(offset >= 0 && offset + PHDR_SIZE <= blob.size) { "program header $index is outside the file" }
            val values = LongArray(8) { u32le(blob, offset + it * 4) }
            require(values[1] + values[4] <= blob.size) { "segment $index exceeds the file" }
            Phdr(index, offset, values)
        }
    }

    private fun expectedHashes(blob: ByteArray, phdrs: List<Phdr>, hashIndex: Int): List<ByteArray> = phdrs.map { p ->
        if (p.index == hashIndex) ByteArray(DIGEST_SIZE)
        else MessageDigest.getInstance("SHA-384").apply { update(blob, p.offset.toInt(), p.filesz.toInt()) }.digest()
    }

    private fun occurrences(blob: ByteArray, value: Long): List<Int> {
        val b0 = (value and 0xFF).toByte(); val b1 = (value shr 8 and 0xFF).toByte()
        val b2 = (value shr 16 and 0xFF).toByte(); val b3 = (value shr 24 and 0xFF).toByte()
        val out = mutableListOf<Int>()
        for (i in 0..blob.size - 4) if (blob[i] == b0 && blob[i + 1] == b1 && blob[i + 2] == b2 && blob[i + 3] == b3) out += i
        return out
    }

    private fun align8(value: Long) = (value + 7) and 7L.inv()

    private fun concat(parts: List<ByteArray>): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var pos = 0
        for (p in parts) { p.copyInto(out, pos); pos += p.size }
        return out
    }

    private fun sameList(a: List<ByteArray>, b: List<ByteArray>) = a.size == b.size && a.indices.all { a[it].contentEquals(b[it]) }

    private fun latin1(bytes: ByteArray) = String(bytes, Charsets.ISO_8859_1)
}
