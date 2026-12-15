package com.efira.app.modem.qc.rfcard

/**
 * Adds LTE CA combos to a base RF card's RES, taking each one's RF route from a donor card. Ported from
 * qcom-rfcard-efs-override (GPL-3.0) tools/res_twca_routes.py main(), without its --marker-index/--marker-sha,
 * --audit-cards and TSV/JSON outputs.
 *
 * For every donor RRC record of a target combo ("sub-variant": the same combo with UL on a different component,
 * or different antennas), the route row is found by its signature — band, UL presence, DL MIMO, UL/DL bandwidth
 * of each component (see [matchTargets]). Every sub-variant must match exactly one donor row, or nothing is built
 * and [Result.rejections] says why. With `ulCa`, a sub-variant with UL on two bands instead takes the donor's row for
 * each band that takes the UL path ([ulCaRows]), and only when those rows are the clean one-per-band set. The donor's descriptors are copied verbatim, so a new route is the donor
 * card's route. The base card's own records, rows, descriptors and mappings stay as they are and in order; only
 * appended to.
 */
object RfCardGenerator {

    /**
     * res_twca_routes.py TARGETS: the Taiwan LTE CA combos the port was written for. Built from 0542 + 0550, this
     * is the RES checked on the phone (EFS layout SHA-256 3d51723e…).
     */
    val ORIGINAL_TARGETS: List<String> = listOf(
        "8A-7A-7A-3A-3A",
        "7A-7A-3A-3A-1A",
        "41C-28A-3A",
        "41C-3A-1A",
        "7A-3C-1A",
        "8A-3C-1A",
    )

    /**
     * B28 combos. The China card 0542 has no LTE CA with B28 at all (only 28A alone), while FET and TWM sites often
     * carry B28 with B7, B3 or B1. All six fit both carriers' channels.
     */
    val B28_TARGETS: List<String> = listOf("28A-7A-3A", "28A-7A-1A", "28A-3A-1A", "28A-7A", "28A-3A", "28A-1A")

    /** What the RF card view starts with. */
    val DEFAULT_TARGETS: List<String> = ORIGINAL_TARGETS + B28_TARGETS

    /** A combo key as res_cht5cc.py simple_lte writes it: band and class letter per component, "41C-28A-3A". */
    private val TARGET = Regex("""\d+[A-Z](-\d+[A-Z])*""")

    /**
     * Targets typed as text (commas, spaces or new lines between them) → the keys, in order, duplicates dropped;
     * the second list holds the words that are not combo keys.
     */
    fun parseTargets(text: String): Pair<List<String>, List<String>> {
        val words = text.split(Regex("[,;\\s]+")).map { it.trim().uppercase() }.filter { it.isNotEmpty() }.distinct()
        return words.partition { TARGET.matches(it) }
    }

    /** One target sub-variant in [Summary.targets] (res_twca_routes.py summary["targets"] entries). */
    class SubVariant(
        val donorRecordIndex: Int,
        val rrcExpression: String,
        val rrcRecordSha256: String,
        val donorField: Int,
        val donorRow: Int,
        val finalRow: Int,
        /** "added", "existing_base" (the base already had this route) or "reused_added". */
        val routeStatus: String,
        val finalRouteIds: List<Int>,
    )

    /** A donor record that kept the build from happening. */
    class RejectedRecord(
        val target: String,
        val recordIndex: Int,
        val expression: String,
        val status: MatchStatus,
        /** The donor rows that matched: none, or more than one. */
        val hits: List<Int>,
    ) {
        override fun toString(): String = "$target record $recordIndex ($expression): ${status.label} $hits"
    }

    /** The numbers of res_twca_routes.py's summary.json, for an accepted build. */
    class Summary(
        val lteBefore: Int,
        val lteAdded: Int,
        val lteAfter: Int,
        val descriptorsBefore: Int,
        val descriptorsAfter: Int,
        val mappingsBefore: Int,
        val mappingsAfter: Int,
        /** Route table field → rows appended, in the order Python's dict holds them. */
        val routeRowsAppended: Map<Int, Int>,
        val routeRowsReusedFromBase: Int,
        val routeRowsReusedFromAdded: Int,
        /** Target → its sub-variants, in donor record order. */
        val targets: Map<String, List<SubVariant>>,
        /** Byte 1 of the MBN-layout DAT, the one the EFS layout drops (summary "metadata_byte"). */
        val metadataByte: Int,
        /** Decompressed size of the new RES (summary "raw_size"). */
        val rawSize: Int,
        /** UL CA records added (summary "ul_ca_records"), each with one route row per UL band. */
        val ulCaRecords: Int = 0,
        /** Route matches of those records (summary "ul_ca_route_rows"). */
        val ulCaRouteRows: Int = 0,
    ) {
        val descriptorsAppended: Int get() = descriptorsAfter - descriptorsBefore
        val mappingsAppended: Int get() = mappingsAfter - mappingsBefore
        val targetRecords: Int get() = targets.values.sumOf { variants -> variants.map { it.rrcRecordSha256 }.distinct().size }
    }

    class Result(
        val targets: List<String>,
        /** Targets the donor has no RRC record for. */
        val missingTargets: List<String>,
        /** Donor records whose route did not match exactly one row. */
        val rejectedRecords: List<RejectedRecord>,
        /** Every reason nothing was built; empty when [efsRes] is there. */
        val rejections: List<String>,
        val summary: Summary?,
        /** The new RES in the MBN layout, `07 <meta:1> <raw_size:u32> <zlib>` (Python's -res.dat). */
        val mbnRes: ByteArray?,
        /** The new RES in the EFS layout, `07 <raw_size:u32> <zlib>`: what goes to `/rfc/XXXX_0_res.dat`. */
        val efsRes: ByteArray?,
        /** The new RES protobuf, decompressed (Python's -res.protobuf). */
        val raw: ByteArray?,
    ) {
        val accepted: Boolean get() = efsRes != null
    }

    private fun rejected(
        targets: List<String>,
        reasons: List<String>,
        missing: List<String> = emptyList(),
        records: List<RejectedRecord> = emptyList(),
    ) = Result(targets, missing, records, reasons, null, null, null, null)

    /**
     * Builds the new RES of [baseMbn] with [targets] taken from [donorMbn]. Never throws on card content: a card
     * that cannot be parsed, a target the donor lacks or a route that does not match exactly one donor row comes
     * back as a [Result] without output. The internal consistency checks of res_twca_routes.py still throw
     * [IllegalStateException]: they mean the port itself went wrong.
     */
    fun generate(baseMbn: ByteArray, donorMbn: ByteArray, targets: List<String> = DEFAULT_TARGETS, ulCa: Boolean = false): Result {
        val base: CardRes
        val donorRaw: ByteArray
        val donor: RouteIndex
        val matches: List<TargetMatch>
        try {
            base = readCard(baseMbn)
            donorRaw = readCard(donorMbn).raw
            donor = routeIndex(donorRaw)
            matches = matchTargets(donorRaw, targets, donor, ulCa)
        } catch (error: IllegalArgumentException) {
            return rejected(targets, listOf("card could not be read: ${error.message}"))
        } catch (error: java.util.zip.DataFormatException) {
            return rejected(targets, listOf("card could not be decompressed: ${error.message}"))
        }
        // res_twca_routes.py main: the base must round-trip, or a rebuilt card would not be comparable to it.
        if (!RfCardMbn.buildDat(base.raw, base.dat[1].toInt() and 0xFF).contentEquals(base.dat)) {
            return rejected(targets, listOf("base DAT round trip failed"))
        }
        val baseResPath = requireNotNull(base.item.path)
        if (!RfCardMbn.rebuildSegment(base.parsed, mapOf(baseResPath to base.dat)).contentEquals(base.segment)) {
            return rejected(targets, listOf("base MCFG segment round trip failed"))
        }

        val found = matches.map { it.target }.toSet()
        val missing = targets.filter { it !in found }
        val invalid = matches.filter { it.status != MatchStatus.UNIQUE && it.status != MatchStatus.UL_CA }
            .map { RejectedRecord(it.target, it.recordIndex, it.expression, it.status, it.hits) }
        if (missing.isNotEmpty() || invalid.isNotEmpty()) {
            val reasons = mutableListOf<String>()
            if (missing.isNotEmpty()) reasons.add("donor has no record of: ${missing.joinToString(", ")}")
            invalid.forEach { reasons.add(it.toString()) }
            return rejected(targets, reasons, missing, invalid)
        }

        val baseTables = try {
            routeNodeTables(base.raw)
        } catch (error: IllegalArgumentException) {
            return rejected(targets, listOf("base route tables could not be read: ${error.message}"))
        }
        val baseRows = routeFields(base.raw)
        val descriptors = baseTables.descriptors.toMutableList()
        val mappings = baseTables.mappings.toMutableList()
        val finalRows = LinkedHashMap<Int, MutableList<List<Int>>>()
        baseRows.forEach { (number, table) -> finalRows[number] = table.toMutableList() }
        val appendedRows = LinkedHashMap<Int, MutableList<List<Int>>>() // Python's defaultdict, insertion order
        val descriptorLookup = HashMap<ByteKey, Int>()
        descriptors.forEachIndexed { index, d -> descriptorLookup.putIfAbsent(d, index) }
        val mappingLookup = HashMap<Pair<ByteKey, ByteKey>, Int>()
        mappings.forEachIndexed { index, (a, b) -> mappingLookup.putIfAbsent(descriptors[a] to descriptors[b], index) }
        val canonicalLookup = HashMap<Pair<Int, CanonicalRow>, Int>()
        val routeOrigin = HashMap<Pair<Int, CanonicalRow>, String>()
        for ((number, table) in finalRows) {
            for ((rowIndex, row) in table.withIndex()) {
                val key = number to canonicalRow(row, descriptors, mappings)
                canonicalLookup.putIfAbsent(key, rowIndex)
                routeOrigin.putIfAbsent(key, "base")
            }
        }

        fun descriptorIndex(raw: ByteKey): Int = descriptorLookup[raw] ?: run {
            descriptors.add(raw)
            (descriptors.size - 1).also { descriptorLookup[raw] = it }
        }

        val finalRowOf = IntArray(matches.size)
        val routeStatusOf = arrayOfNulls<String>(matches.size)
        for ((m, match) in matches.withIndex()) {
            val number = match.field
            val donorRow = donor.rows.getValue(number)[match.donorRow!!]
            val key = number to canonicalRow(donorRow, donor.descriptors, donor.mappings)
            val existing = canonicalLookup[key]
            if (existing != null) {
                finalRowOf[m] = existing
                routeStatusOf[m] = if (routeOrigin[key] == "base") "existing_base" else "reused_added"
                continue
            }
            val routeIds = donorRow.dropLast(1).map { donorRouteId ->
                val (donorA, donorB) = donor.mappings[donorRouteId]
                val rawPair = donor.descriptors[donorA] to donor.descriptors[donorB]
                mappingLookup[rawPair] ?: run {
                    val baseA = descriptorIndex(rawPair.first)
                    val baseB = descriptorIndex(rawPair.second)
                    mappings.add(baseA to baseB)
                    (mappings.size - 1).also { mappingLookup[rawPair] = it }
                }
            }
            val newRow = routeIds + donorRow.last()
            finalRows.getOrPut(number) { mutableListOf() }.add(newRow)
            appendedRows.getOrPut(number) { mutableListOf() }.add(newRow)
            finalRowOf[m] = finalRows.getValue(number).size - 1
            routeStatusOf[m] = "added"
            canonicalLookup[key] = finalRowOf[m]
            routeOrigin[key] = "added"
        }

        val newField6 = replaceFields(
            baseTables.top6,
            mapOf(
                1 to concat(descriptors.map { it.bytes }),
                2 to descriptors.size.toLong(),
                3 to concat(mappings.map { (a, b) -> u16Row(listOf(a, b)) }),
                4 to mappings.size.toLong(),
            ),
        )
        val baseField5 = field(protobufFields(base.raw), 5).valueBytes
        val baseField5Entries = protobufFields(baseField5)
        val replacements = LinkedHashMap<Int, Any>()
        val pendingInserts = mutableListOf<Triple<Int, Int, ByteArray>>()
        for ((number, table) in appendedRows) {
            val payload = concat(table.map(::u16Row))
            val existing = baseField5Entries.filter { it.number == number }
            if (existing.isNotEmpty()) {
                replacements[number] = existing[0].valueBytes + payload
            } else {
                // res_twca_routes.py main: a table the base lacks goes after the highest lower table it has.
                val lower = TABLE_FOR_COMPONENTS.values.filter { candidate ->
                    candidate < number && baseField5Entries.any { it.number == candidate }
                }
                if (lower.isEmpty()) return rejected(targets, listOf("cannot place new route field $number"))
                pendingInserts.add(Triple(lower.max(), number, payload))
            }
        }
        var newField5 = if (replacements.isNotEmpty()) replaceFields(baseField5, replacements) else baseField5
        for ((existingNumber, newNumber, payload) in pendingInserts) {
            newField5 = insertAfter(newField5, existingNumber, newNumber, payload)
        }

        val baseRecords = base.records
        // A UL CA record has one match per route row; the RRC record itself goes in once.
        val addedRecords = matches.map { it.record }.distinct()
        if (addedRecords.toSet().intersect(baseRecords.toSet()).isNotEmpty()) {
            return rejected(targets, listOf("a donor RRC record already exists in base"))
        }
        val records = baseRecords + addedRecords
        val newRrc = replaceFields(
            base.rrcRaw,
            mapOf(3 to concat(records.map { it.bytes }), 7 to records.size.toLong()),
        )
        val newRaw = replaceFields(base.raw, mapOf(5 to newField5, 6 to newField6, 7 to newRrc))
        val dat = RfCardMbn.buildDat(newRaw, base.dat[1].toInt() and 0xFF)
        val segment = RfCardMbn.rebuildSegment(base.parsed, mapOf(baseResPath to dat))

        // res_twca_routes.py main's validation, check for check.
        check(rrcRecords(newRaw) == records) { "RRC append validation failed" }
        val checkTables = routeNodeTables(newRaw)
        check(checkTables.descriptors.take(baseTables.descriptors.size) == baseTables.descriptors) { "original descriptors changed" }
        check(checkTables.mappings.take(baseTables.mappings.size) == baseTables.mappings) { "original mappings changed" }
        check(checkTables.descriptors == descriptors && checkTables.mappings == mappings) { "route table round trip failed" }
        val checkRows = routeFields(newRaw)
        check(checkRows == finalRows) { "route rows changed during protobuf rebuild" }
        for ((number, table) in baseRows) {
            check(checkRows.getValue(number).take(table.size) == table) { "original route field $number changed" }
        }
        for ((m, match) in matches.withIndex()) {
            val row = checkRows.getValue(match.field)[finalRowOf[m]]
            val expected = canonicalRow(donor.rows.getValue(match.field)[match.donorRow!!], donor.descriptors, donor.mappings)
            check(canonicalRow(row, checkTables.descriptors, checkTables.mappings) == expected) {
                "route descriptor mismatch for ${match.target}"
            }
            for (routeId in row.dropLast(1)) {
                val (a, b) = checkTables.mappings[routeId]
                check(a < checkTables.descriptors.size && b < checkTables.descriptors.size) {
                    "dangling descriptor in route ID $routeId"
                }
            }
        }
        val oldTop = protobufFields(base.raw)
        val newTop = protobufFields(newRaw)
        check(oldTop.map { it.number } == newTop.map { it.number }) { "top-level field order changed" }
        oldTop.zip(newTop).forEach { (old, new) ->
            check(old.number in setOf(5, 6, 7) || old.sameValue(new)) { "top-level field ${old.number} changed" }
        }
        val oldRrc = protobufFields(base.rrcRaw)
        val newRrcFields = protobufFields(newRrc)
        check(oldRrc.map { it.number } == newRrcFields.map { it.number }) { "RRC field order changed" }
        oldRrc.zip(newRrcFields).forEach { (old, new) ->
            check(old.number in setOf(3, 7) || old.sameValue(new)) { "RRC field ${old.number} changed" }
        }
        val rebuilt = RfCardMbn.parseSegment(segment).items.first { it.path == baseResPath }
        check(rebuilt.data!!.contentEquals(dat)) { "MCFG segment validation failed" }

        val targetSummary = LinkedHashMap<String, MutableList<SubVariant>>()
        for ((m, match) in matches.withIndex()) {
            val finalRow = finalRows.getValue(match.field)[finalRowOf[m]]
            targetSummary.getOrPut(match.target) { mutableListOf() }.add(
                SubVariant(
                    match.recordIndex, match.expression, sha256Hex(match.record.bytes), match.field,
                    match.donorRow!!, finalRowOf[m], routeStatusOf[m]!!, finalRow.dropLast(1),
                ),
            )
        }
        val summary = Summary(
            lteBefore = baseRecords.size,
            lteAdded = addedRecords.size,
            lteAfter = records.size,
            descriptorsBefore = baseTables.descriptors.size,
            descriptorsAfter = descriptors.size,
            mappingsBefore = baseTables.mappings.size,
            mappingsAfter = mappings.size,
            routeRowsAppended = appendedRows.mapValuesTo(LinkedHashMap()) { it.value.size },
            routeRowsReusedFromBase = routeStatusOf.count { it == "existing_base" },
            routeRowsReusedFromAdded = routeStatusOf.count { it == "reused_added" },
            targets = targetSummary,
            metadataByte = dat[1].toInt() and 0xFF,
            rawSize = newRaw.size,
            ulCaRecords = matches.filter { it.status == MatchStatus.UL_CA }.map { it.record }.distinct().size,
            ulCaRouteRows = matches.count { it.status == MatchStatus.UL_CA },
        )
        return Result(targets, emptyList(), emptyList(), emptyList(), summary, dat, RfCardMbn.toEfs(dat), newRaw)
    }

    /**
     * Inserts a length-delimited field after the last occurrence of [existingNumber] (res_twca_routes.py
     * insert_after_protobuf); [newNumber] must not be there yet.
     */
    internal fun insertAfter(data: ByteArray, existingNumber: Int, newNumber: Int, payload: ByteArray): ByteArray {
        val entries = protobufFields(data)
        val matches = entries.filter { it.number == existingNumber }
        if (matches.isEmpty()) throw IllegalArgumentException("field $existingNumber not found")
        if (entries.any { it.number == newNumber }) throw IllegalArgumentException("field $newNumber already exists")
        val position = matches.last().end
        val encoded = encodeVarint((newNumber.toLong() shl 3) or 2) + encodeVarint(payload.size.toLong()) + payload
        return data.copyOfRange(0, position) + encoded + data.copyOfRange(position, data.size)
    }

    /** uint16 little-endian values (Python's `struct.pack(f"<{n}H", *row)`). */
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
