package im.hiroki.rfcardstudio.rfcard

/**
 * Adds LTE CA combos to a base RF card's RES, taking each one's RF route from a donor card. Ported from
 * qcom-rfcard-efs-override (GPL-3.0) tools/res_twca_routes.py main(), without its --marker-index/--marker-sha,
 * --audit-cards and TSV/JSON outputs.
 *
 * For every donor RRC record of a target combo ("sub-variant": the same combo with UL on a different component,
 * or different antennas), the route row is found by its signature — band, UL presence, DL MIMO, UL/DL bandwidth
 * of each component (see [matchTargets]). With `ulCa`, a sub-variant with UL on two bands instead takes the donor's
 * row for each band that takes the UL path ([ulCaRows]), and only when those rows are the clean one-per-band set.
 *
 * A route ID is a mapping (descriptor, sr_rsrc_idx): the descriptor is copied from the donor, but the second index
 * points into the card's own LTE resources (field 5.31, its own sig_path numbering), so it is never copied: the
 * donor row is translated to the base card's resources by [ResourceTranslator], and a resource the base can express
 * but lacks is appended to 5.31. A sub-variant whose route does not match one donor row, or whose row the base card
 * cannot express (a path it has no counterpart for, mid/high-band paths it never routes together, or bands that
 * would share an LNA input in its cmn), is left out and listed; the rest is built. The base card's own records, descriptors, mappings and resources stay as they are
 * and in order; only appended to. New route rows are inserted where they sort ([rowBandKey]), not appended: the
 * modem finds a row with a lower-bound search over the table in that order, so a row out of order is never found and
 * the RF allocation for its combo fails (TRM then takes the modem down). The build checks the order and that the
 * search finds every row.
 *
 * Several donors can be given: each adds the sub-variants the ones before it did not give. Every donor is translated
 * against the base card as shipped, never against what an earlier donor added, so a merged build holds nothing a
 * build from one of the donors alone would not.
 *
 * [generate]'s fiveGOnly cards (res_twca_routes.py `--endc-nrca-donor`) give EN-DC and NR-CA combos only, after every
 * donor: no LTE CA comes from them, so the LTE build is the one without them. They may come from another phone's
 * firmware; their rows are translated to the phone card's own resources and checked like any donor's. An NR-CA record
 * of theirs is left out when its power class is one the base card and the donors never give ([RfCardNrca.powerClass]):
 * the POCO F8 Ultra's cards have records of power class 1.5 (two n41 / n77 / n78 transmitters added up), the OnePlus 13's
 * and 15's none. 2026-12-18: a China OnePlus 15 (card 0305, one TX path on n41) on China Mobile SA would not connect on
 * n41, only on n28, with the built-in pack; the build held two such records, n41A-n28A and n41C-n28A.
 *
 * With fiveGNewBandsOnly (res_twca_routes.py `--donor-new-bands-only`) a fiveGOnly card adds only to what the phone's
 * own cards lack ([RfCardEndc.Own]): records of bands the build before those cards has no record of, made of band
 * groups it has. Every record and band group of the phone's own cards then stands as it is with nothing beside it.
 * 2026-12-19: the same OnePlus 15 crashed on n41 (trm_rf_alloc) with the pack on after 1.4.5 too, and not with it off;
 * of the 233 records the pack gave its 0305, 230 were of bands the phone's own cards combine, with 43 band groups those
 * cards do not have. What among them it was is not found, so the app asks the phone ([FiveGAddBack]): that build is the
 * baseline of a test that gives the rest back by halves (fiveGWholeBands), and what the test leaves out stays out of
 * later builds (fiveGHeldBands).
 */
object RfCardGenerator {

    /** res_twca_routes.py TARGETS: the Taiwan LTE CA combos the port was written for. */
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
     * carry B28 with B7, B3 or B1. All six fit both carriers' channels; the donor (the international card) says how
     * the phone pairs B28 with the others.
     */
    val B28_TARGETS: List<String> = listOf("28A-7A-3A", "28A-7A-1A", "28A-3A-1A", "28A-7A", "28A-3A", "28A-1A")

    /**
     * Every combo above: [generate]'s default, and what the app looked for up to 1.1.3 (its build ran on the
     * OnePlus 13). The app now passes null, every combo the donors have. Sub-variants the phone's card cannot route
     * (B7 with four antennas on 0542, or band pairs 0542 never routes together) are left out and listed, not built.
     */
    val DEFAULT_TARGETS: List<String> = ORIGINAL_TARGETS + B28_TARGETS

    /** UL CA on by default: the B28 combos' UL CA sub-variants are most of what 0542 can take of them. */
    const val DEFAULT_UL_CA: Boolean = true

    /**
     * What the RF card view starts «Lower MIMO to fit» at. On: the lowered build (0542 + 0850, EFS 92cdf39b…) ran on
     * the phone without a modem crash (2026-12-15 22:29), though FET had not configured a B7 combo by then; the switch
     * stays until one has been seen in use. [generate] itself lowers nothing unless asked.
     */
    const val DEFAULT_LOWER_MIMO: Boolean = true

    /**
     * What the RF card view starts «EN-DC» at: on. Every EN-DC combo the donor has and the base lacks, translated as
     * [RfCardEndc] does (with targets given, only those of the Taiwan bands, [RfCardEndc.DEFAULT_LTE_BANDS] and
     * [RfCardEndc.DEFAULT_NR_BANDS]); with «Lower MIMO to fit» lowered ones too. With n78 the networks schedule EN-DC almost always, so the LTE combos above alone are
     * rarely used (telecom-watch, 2026-12-15/16). [generate] adds none unless asked.
     */
    const val DEFAULT_ENDC: Boolean = true

    /**
     * What the RF card view starts «NR-CA (SA)» at: on. Every NR-CA combo the donor has and the base lacks, n78
     * intra-band (n78C, n78A + n78A) and the other bands with it, translated and checked as [RfCardNrca] does (with
     * targets given, only the Taiwan NR bands, [RfCardEndc.DEFAULT_NR_BANDS]). [generate] adds none unless asked.
     */
    const val DEFAULT_NRCA: Boolean = true

    /**
     * Every combo key of [raw]'s LTE CA records that has a route table (one to five components), in record order
     * (res_twca_routes.py combo_keys): what `targets = null` ([generate]) looks for in each donor.
     */
    fun comboKeys(raw: ByteArray): List<String> =
        rrcRecords(raw).filter { components(it.bytes).size in TABLE_FOR_COMPONENTS }
            .map { simpleLte(lteExpression(it.bytes)) }.distinct()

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
        /** Bands taken at 2RX where the donor's sub-variant has 4RX ([generate]'s lowerMimo); empty otherwise. */
        val loweredBands: List<Int> = emptyList(),
        /** The donor it came from, as named in [generate]'s donors; empty when the donor was not named. */
        val donorCard: String = "",
    )

    /**
     * A donor record left out of the build (res_twca_routes.py summary["dropped_records"]): its route did not match
     * exactly one donor row ([status] says how, [hits] lists the rows), or the matched row could not be expressed in
     * the base card's resources ([status] null).
     */
    class RejectedRecord(
        val target: String,
        val recordIndex: Int,
        val expression: String,
        val status: MatchStatus?,
        val hits: List<Int>,
        val reason: String,
    ) {
        override fun toString(): String = "$target record $recordIndex ($expression): $reason"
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
        /** Field 5.31 LTE resources before and after (summary "lte_resources_before" / "_after"). */
        val resourcesBefore: Int = 0,
        val resourcesAfter: Int = 0,
        /** Sub-variants built with lowered MIMO: RRC records made here, not the donor's (summary "lowered_records"). */
        val loweredRecords: Int = 0,
        /** The EN-DC step's report (summary "endc"), when it ran. */
        val endc: RfCardEndc.Summary? = null,
        /** The NR-CA step's report (summary "nrca"), when it ran. */
        val nrca: RfCardNrca.Summary? = null,
        /** Donor → LTE records it added, in the order the donors were given (summary "added_by_donor"). */
        val addedByDonor: Map<String, Int> = emptyMap(),
    ) {
        val descriptorsAppended: Int get() = descriptorsAfter - descriptorsBefore
        val mappingsAppended: Int get() = mappingsAfter - mappingsBefore
        val resourcesAppended: Int get() = resourcesAfter - resourcesBefore
        val targetRecords: Int get() = targets.values.sumOf { variants -> variants.map { it.rrcRecordSha256 }.distinct().size }
    }

    class Result(
        val targets: List<String>,
        /** Targets the donor has no RRC record for. */
        val missingTargets: List<String>,
        /** Donor records left out, each with why (summary "dropped_records"). */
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
        /** Targets the donor has records for, none of which went in (summary "targets_not_built"). */
        val unbuiltTargets: List<String> = emptyList(),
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
     * The matched donor row of a [TargetMatch] and the base resources picked for it. [record], [expression] and
     * [descriptors] are the donor's, or the lowered sub-variant's when [loweredBands] is not empty.
     */
    private class Planned(
        val donor: Donor,
        val match: TargetMatch,
        val picks: List<ResourcePick>,
        val record: ByteKey,
        val expression: String,
        val descriptors: List<ByteKey>,
        val loweredBands: List<Int>,
    )

    /**
     * One donor card as read, with its translator to the base card. Nothing in it depends on the other donors, so a
     * [DonorCache] can keep it for the next build of the same base.
     */
    private class Donor(val card: String, val raw: ByteArray, ulCa: Boolean, targets: List<String>, base: BaseTables, every: Boolean) {
        val index: RouteIndex = routeIndex(raw)
        val matches: List<TargetMatch> = matchTargets(raw, targets, index, ulCa, txVariants = every)
        val resources: List<List<Int>> = lteResources(raw)
        val records: List<ByteKey> = rrcRecords(raw)
        val translator = ResourceTranslator(
            base.resources, index.descriptors, index.mappings, resources,
            base.tables.descriptors, base.tables.mappings, base.rows, index.rows, base.lna, base.trackers,
        )
    }

    private class BaseTables(
        val tables: RouteNodeTables,
        val rows: LinkedHashMap<Int, List<List<Int>>>,
        val resources: List<List<Int>>,
        val lna: Map<Int, Set<Pair<Int, Int>>>,
        val trackers: Map<Int, Set<Pair<Int, Int>>>,
    )

    /**
     * Donors read for one base card and one set of switches, kept from one [generate] to the next ([RfCardDonor.choose]
     * builds each donor alone, then all of them merged: the merge reuses what the single builds read and translated).
     * A donor is kept by its card id and targets; with targets null its matches are all its records either way. Each
     * donor is used by one build at a time.
     */
    class DonorCache {
        internal val donors = java.util.concurrent.ConcurrentHashMap<Pair<String, List<String>?>, Any>()
        internal val endc = RfCardEndc.Translators()

        /**
         * The build of [card] alone is over ([RfCardDonor.choose]): a card that was accepted stays for the merged
         * build, the others are not asked for again and go ([RfCardEndc.Translators.settle]).
         */
        internal fun settle(card: String, keep: Boolean) {
            if (!keep) donors.keys.removeIf { it.first == card }
            endc.settle(card, keep)
        }
    }

    /** RRC dl_ant at 4 layers → the same class at 2 (res_twca_routes.py LOWER_ANTENNAS): class A 3 → 2, class C 8 → 6. */
    private val LOWER_ANTENNAS = mapOf(3 to 2, 8 to 6)

    /**
     * The RRC record with the [lowered] row components at 2 layers, and the row's descriptors with those at 2RX
     * (res_twca_routes.py lower_record). A row component is matched to its record component by signature. Records of
     * one combo that differ in MIMO differ in the dl_ant bytes only (checked on cards 0542, 0550, 0850), and a 2RX
     * descriptor is its 4RX twin with byte 2 = 0x12. Null when a lowered component has no 2-layer form.
     */
    internal fun lowerRecord(record: ByteArray, rowDescriptors: List<ByteKey>, lowered: List<Int>): Pair<ByteArray, List<ByteKey>>? {
        val parts = components(record)
        val used = HashSet<Int>()
        val out = record.copyOf()
        val descriptors = rowDescriptors.toMutableList()
        for (i in lowered) {
            val signature = descriptorSignature(descriptors[i].bytes)
            val j = parts.indices.firstOrNull { j ->
                j !in used && parts[j].dlAnt in LOWER_ANTENNAS && runCatching { componentSignature(parts[j]) }.getOrNull() == signature
            } ?: return null
            used.add(j)
            out[2 + 8 * j + 3] = LOWER_ANTENNAS.getValue(parts[j].dlAnt).toByte()
            descriptors[i] = ByteKey(RfDescriptor.atTwoLayers(descriptors[i].bytes))
        }
        return out to descriptors
    }

    /**
     * Builds the new RES of [baseMbn] with [targets] taken from [donorMbn] (res_twca_routes.py main). A sub-variant
     * goes in only when its donor route matched exactly one row and that row could be expressed in the base card's
     * resources ([ResourceTranslator]); the others are listed in [Result.rejectedRecords], and a target with none
     * left in [Result.unbuiltTargets]. Nothing is built only when no sub-variant is left. Never throws on card
     * content; the internal consistency checks of res_twca_routes.py still throw [IllegalStateException]: they mean
     * the port itself went wrong.
     *
     * [targets] null takes every combo the donors have ([comboKeys], res_twca_routes.py `--targets all`), and the
     * EN-DC step then every band too instead of the Taiwan ones: whatever the phone card's paths can carry goes in. A
     * record whose rows differ only in byte 11 then goes in with all of them ([MatchStatus.TX_VARIANTS]).
     */
    fun generate(
        baseMbn: ByteArray,
        donorMbn: ByteArray,
        targets: List<String>? = DEFAULT_TARGETS,
        ulCa: Boolean = DEFAULT_UL_CA,
        lowerMimo: Boolean = false,
        endc: Boolean = false,
        nrca: Boolean = false,
    ): Result = generate(baseMbn, listOf("" to donorMbn), targets, ulCa, lowerMimo, endc, nrca = nrca)

    /**
     * [generate] from several [donors] (card id → MBN), the first one first: the later ones only add what is missing.
     * [fiveGOnly] (card id → MBN, or a RES out of a [FiveGPack]) add EN-DC and NR-CA combos only, after every donor, and
     * with [fiveGNewBandsOnly] only those of bands the build has none of (see the class), besides every one of the
     * band sets in [fiveGWholeBands] (res_twca_routes.py `--donor-whole-bands`; [FiveGAddBack]); or, with
     * [fiveGHeldBands], every one but those of the band sets in it (`--donor-held-bands`), which stay as
     * fiveGNewBandsOnly has them.
     */
    fun generate(
        baseMbn: ByteArray,
        donors: List<Pair<String, ByteArray>>,
        wanted: List<String>? = DEFAULT_TARGETS,
        ulCa: Boolean = DEFAULT_UL_CA,
        lowerMimo: Boolean = false,
        endc: Boolean = false,
        cache: DonorCache? = null,
        nrca: Boolean = false,
        fiveGOnly: List<Pair<String, ByteArray>> = emptyList(),
        fiveGNewBandsOnly: Boolean = false,
        fiveGWholeBands: Set<Set<Pair<Int, Int>>> = emptySet(),
        fiveGHeldBands: Set<Set<Pair<Int, Int>>>? = null,
    ): Result {
        require(donors.isNotEmpty()) { "no donor card" }
        require(fiveGNewBandsOnly || fiveGWholeBands.isEmpty() && fiveGHeldBands == null) { "fiveGWholeBands and fiveGHeldBands go with fiveGNewBandsOnly" }
        require(fiveGWholeBands.isEmpty() || fiveGHeldBands == null) { "fiveGWholeBands or fiveGHeldBands, not both" }
        val base: CardRes
        val donorCards: List<Donor>
        val baseTables: RouteNodeTables
        val baseRows: LinkedHashMap<Int, List<List<Int>>>
        val baseResources: List<List<Int>>
        val baseLna: Map<Int, Set<Pair<Int, Int>>>
        val targets: List<String>
        val fiveGRaws: List<Pair<String, ByteArray>>
        try {
            base = readCard(baseMbn)
            baseTables = routeNodeTables(base.raw)
            baseRows = routeFields(base.raw)
            baseResources = lteResources(base.raw)
            baseLna = lnaPorts(cardCmn(base))
            val shared = BaseTables(baseTables, baseRows, baseResources, baseLna, trackerPorts(cardCmn(base)))
            val donorRaws = donors.map { (card, mbn) -> card to readCard(mbn).raw }
            targets = wanted ?: donorRaws.flatMap { comboKeys(it.second) }.distinct()
            fiveGRaws = fiveGOnly.map { (card, bytes) -> card to if (RfCardMbn.isMbn(bytes)) readCard(bytes).raw else bytes }
            donorCards = donorRaws.map { (card, raw) ->
                if (cache == null || card.isEmpty()) Donor(card, raw, ulCa, targets, shared, wanted == null)
                else cache.donors.getOrPut(card to wanted) { Donor(card, raw, ulCa, targets, shared, wanted == null) } as Donor
            }
        } catch (error: IllegalArgumentException) {
            return rejected(wanted.orEmpty(), listOf("card could not be read: ${error.message}"))
        } catch (error: java.util.zip.DataFormatException) {
            return rejected(wanted.orEmpty(), listOf("card could not be decompressed: ${error.message}"))
        }
        // Descriptors are copied from the donor as they are, so they must be in the base card's layout ([RfDescriptor]).
        val baseSize = baseTables.descriptors.firstOrNull()?.bytes?.size
        val otherLayout = donorCards.filter { it.index.descriptors.firstOrNull()?.bytes?.size != baseSize }.map { it.card } +
            fiveGRaws.filter { routeNodeTables(it.second).descriptors.firstOrNull()?.bytes?.size != baseSize }.map { it.first }
        if (otherLayout.isNotEmpty()) {
            return rejected(
                targets,
                otherLayout.map { "donor $it: its route descriptors are not in the phone card's layout ($baseSize bytes)" },
            )
        }
        // res_twca_routes.py main: the base must round-trip, or a rebuilt card would not be comparable to it.
        if (!RfCardMbn.buildDat(base.raw, base.dat[1].toInt() and 0xFF).contentEquals(base.dat)) {
            return rejected(targets, listOf("base DAT round trip failed"))
        }
        val baseResPath = requireNotNull(base.item.path)
        if (!RfCardMbn.rebuildSegment(base.parsed, mapOf(baseResPath to base.dat)).contentEquals(base.segment)) {
            return rejected(targets, listOf("base MCFG segment round trip failed"))
        }
        // A sub-variant (RRC record) goes in only when every one of its donor rows matched and translated.
        val qam = ulQamIndexes(base.records)
        val baseRecordSet = base.records.toSet()
        val taken = base.records.toHashSet()
        val allDropped = LinkedHashMap<ByteKey, RejectedRecord>()
        val planned = ArrayList<Planned>()
        for (donor in donorCards) {
            val (plans, left) = planDonor(donor, donor.translator, lowerMimo, baseRecordSet, taken, qam)
            planned += plans
            plans.forEach { taken.add(it.record) }
            left.forEach { (record, why) -> allDropped.putIfAbsent(record, why) }
        }
        // What one donor could not give but another did is not left out.
        val dropped = allDropped.filterKeys { it !in taken || it in baseRecordSet }
        val allMatches = donorCards.flatMap { it.matches }
        val found = allMatches.map { it.target }.toSet()
        val kept = planned.map { it.match.target }.toSet()
        val missing = targets.filter { it !in found }
        val unbuilt = targets.filter { it in found && it !in kept }
        if (planned.isEmpty()) {
            val reasons = mutableListOf("nothing to build")
            if (missing.isNotEmpty()) reasons.add("donor has no record of: ${missing.joinToString(", ")}")
            dropped.values.forEach { reasons.add(it.toString()) }
            return rejected(targets, reasons, missing, dropped.values.toList())
        }
        val matches = planned.map { it.match }

        val descriptors = baseTables.descriptors.toMutableList()
        val mappings = baseTables.mappings.toMutableList()
        val resources = baseResources.toMutableList()
        val finalRows = LinkedHashMap<Int, MutableList<List<Int>>>()
        baseRows.forEach { (number, table) -> finalRows[number] = table.toMutableList() }
        val appendedRows = LinkedHashMap<Int, MutableList<List<Int>>>() // Python's defaultdict, insertion order
        val descriptorLookup = HashMap<ByteKey, Int>()
        descriptors.forEachIndexed { index, d -> descriptorLookup.putIfAbsent(d, index) }
        val resourceLookup = HashMap<List<Int>, Int>()
        resources.forEachIndexed { index, v -> resourceLookup.putIfAbsent(v, index) }
        val mappingLookup = HashMap<Pair<ByteKey, Int>, Int>()
        mappings.forEachIndexed { index, (a, b) -> mappingLookup.putIfAbsent(descriptors[a] to b, index) }
        val canonicalLookup = HashMap<Pair<Int, ResourceRow>, Int>()
        val routeOrigin = HashMap<Pair<Int, ResourceRow>, String>()
        for ((number, table) in finalRows) {
            for ((rowIndex, row) in table.withIndex()) {
                val key = number to resourceRow(row, descriptors, mappings, resources)
                canonicalLookup.putIfAbsent(key, rowIndex)
                routeOrigin.putIfAbsent(key, "base")
            }
        }

        // (field, descriptors) → row. The modem matches a configuration on the descriptors, so of two rows with the
        // same ones only the first is ever used: another donor's row for them is not added.
        val descriptorRows = HashMap<Pair<Int, List<ByteKey>>, Int>()
        for ((number, table) in finalRows) {
            table.forEachIndexed { rowIndex, row ->
                descriptorRows.putIfAbsent(number to row.dropLast(1).map { descriptors[mappings[it].first] }, rowIndex)
            }
        }

        val finalRowOf = IntArray(matches.size)
        val routeStatusOf = arrayOfNulls<String>(matches.size)
        val expectedOf = arrayOfNulls<ResourceRow>(matches.size)
        for ((m, plan) in planned.withIndex()) {
            val match = plan.match
            val number = match.field
            val donorRow = plan.donor.index.rows.getValue(number)[match.donorRow!!]
            val picked = plan.picks.map { pick ->
                pick.index ?: resourceLookup[pick.values!!] ?: run {
                    resources.add(pick.values!!)
                    (resources.size - 1).also { resourceLookup[pick.values] = it }
                }
            }
            val parts = plan.descriptors.zip(picked)
            val expected = ResourceRow(parts.map { (d, b) -> d to resources[b] }, donorRow.last())
            expectedOf[m] = expected
            val key = number to expected
            val existing = canonicalLookup[key]
            if (existing != null) {
                finalRowOf[m] = existing
                routeStatusOf[m] = if (routeOrigin[key] == "base") "existing_base" else "reused_added"
                continue
            }
            val same = descriptorRows[number to plan.descriptors]
            if (same != null && plan.donor !== donorCards.first()) {
                finalRowOf[m] = same
                expectedOf[m] = resourceRow(finalRows.getValue(number)[same], descriptors, mappings, resources)
                routeStatusOf[m] = if (same < (baseRows[number]?.size ?: 0)) "existing_base" else "reused_added"
                continue
            }
            val routeIds = parts.map { (descriptor, b) ->
                mappingLookup[descriptor to b] ?: run {
                    val a = descriptorLookup[descriptor] ?: run {
                        descriptors.add(descriptor)
                        (descriptors.size - 1).also { descriptorLookup[descriptor] = it }
                    }
                    mappings.add(a to b)
                    (mappings.size - 1).also { mappingLookup[descriptor to b] = it }
                }
            }
            val newRow = routeIds + donorRow.last()
            finalRows.getOrPut(number) { mutableListOf() }.add(newRow)
            appendedRows.getOrPut(number) { mutableListOf() }.add(newRow)
            finalRowOf[m] = finalRows.getValue(number).size - 1
            routeStatusOf[m] = "added"
            canonicalLookup[key] = finalRowOf[m]
            routeOrigin[key] = "added"
            descriptorRows.putIfAbsent(number to plan.descriptors, finalRowOf[m])
        }

        // res_twca_routes.py main: put every added row where it sorts (after rows with an equal key), renumber.
        for ((number, table) in baseRows) {
            if (bandOrderInversions(table, descriptors, mappings).isNotEmpty()) {
                return rejected(targets, listOf("base route field $number is not in band order; cannot insert rows into it"))
            }
        }
        val positionOf = HashMap<Int, Pair<Map<Pair<Boolean, Int>, Int>, Int>>() // tag (added?, index) → final index
        for ((number, added) in appendedRows) {
            val baseCount = baseRows[number]?.size ?: 0
            val tags = MutableList(baseCount) { false to it }
            val merged = (baseRows[number] ?: emptyList()).toMutableList()
            for ((k, row) in added.withIndex()) {
                val keys = merged.map { rowBandKey(it, descriptors, mappings) }
                val at = upperBound(keys, rowBandKey(row, descriptors, mappings))
                merged.add(at, row)
                tags.add(at, true to k)
            }
            finalRows[number] = merged
            positionOf[number] = tags.withIndex().associate { (index, tag) -> tag to index } to baseCount
        }
        for ((m, match) in matches.withIndex()) {
            val (positions, baseCount) = positionOf[match.field] ?: continue
            val old = finalRowOf[m]
            finalRowOf[m] = positions.getValue(if (old < baseCount) false to old else true to old - baseCount)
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
        for (number in appendedRows.keys) {
            val payload = concat(finalRows.getValue(number).map(::u16Row))
            val existing = baseField5Entries.filter { it.number == number }
            if (existing.isNotEmpty()) {
                replacements[number] = payload
            } else {
                // res_twca_routes.py main: a table the base lacks goes after the highest lower table it has.
                val lower = TABLE_FOR_COMPONENTS.values.filter { candidate ->
                    candidate < number && baseField5Entries.any { it.number == candidate }
                }
                if (lower.isEmpty()) return rejected(targets, listOf("cannot place new route field $number"))
                pendingInserts.add(Triple(lower.max(), number, payload))
            }
        }
        val newResources = resources.size > baseResources.size
        if (newResources) replacements[32] = resources.size.toLong()
        var newField5 = if (replacements.isNotEmpty()) replaceFields(baseField5, replacements) else baseField5
        for ((existingNumber, newNumber, payload) in pendingInserts) {
            newField5 = insertAfter(newField5, existingNumber, newNumber, payload)
        }
        if (newResources) {
            newField5 = insertRepeatedAfter(newField5, 31, resources.drop(baseResources.size).map(::encodeResource))
        }

        val baseRecords = base.records
        // A UL CA record has one match per route row; the RRC record itself goes in once.
        val addedRecords = planned.map { it.record }.distinct()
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
        val checkResources = lteResources(newRaw)
        check(checkTables.descriptors.take(baseTables.descriptors.size) == baseTables.descriptors) { "original descriptors changed" }
        check(checkTables.mappings.take(baseTables.mappings.size) == baseTables.mappings) { "original mappings changed" }
        check(checkResources.take(baseResources.size) == baseResources) { "original 5.31 resources changed" }
        check(checkTables.descriptors == descriptors && checkTables.mappings == mappings && checkResources == resources) { "route table round trip failed" }
        for ((a, b) in checkTables.mappings.drop(baseTables.mappings.size)) {
            check(a < checkTables.descriptors.size && b < checkResources.size) { "a new mapping points outside field 6.1 or 5.31" }
        }
        val checkRows = routeFields(newRaw)
        check(checkRows == finalRows) { "route rows changed during protobuf rebuild" }
        for ((number, table) in baseRows) {
            val addedAt = positionOf[number]?.first?.filterKeys { it.first }?.values?.toSet() ?: emptySet()
            val keptRows = checkRows.getValue(number).filterIndexed { index, _ -> index !in addedAt }
            check(keptRows == table) { "original route field $number changed" }
        }
        for ((number, table) in checkRows) {
            check(bandOrderInversions(table, checkTables.descriptors, checkTables.mappings).isEmpty()) {
                "route field $number is out of band order"
            }
        }
        for ((m, match) in matches.withIndex()) {
            check(reachable(checkRows.getValue(match.field), finalRowOf[m], checkTables.descriptors, checkTables.mappings)) {
                "route row for ${match.target} would not be found by the modem's search"
            }
            val row = checkRows.getValue(match.field)[finalRowOf[m]]
            check(resourceRow(row, checkTables.descriptors, checkTables.mappings, checkResources) == expectedOf[m]) {
                "route mismatch for ${match.target}"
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

        // res_twca_routes.py --endc: the EN-DC combos go on top of the LTE build ([RfCardEndc]); then the fiveGOnly cards'.
        val fiveGDonors = donorCards.map { it.card to it.raw } + fiveGRaws
        var outRaw = newRaw
        var outDat = dat
        var endcSummary: RfCardEndc.Summary? = null
        if (endc) {
            val reports = ArrayList<Pair<String, RfCardEndc.Summary>>()
            val skipped = LinkedHashMap<String, String>()
            var ownEndc: RfCardEndc.Own? = null
            for ((index, donor) in fiveGDonors.withIndex()) {
                val (card, raw) = donor
                // With fiveGNewBandsOnly a fiveGOnly card adds to what the build holds when the first of them is
                // reached, and to nothing an earlier one of them gave.
                if (fiveGNewBandsOnly && index >= donorCards.size && ownEndc == null && RfCardEndc.hasEndc(outRaw)) {
                    ownEndc = RfCardEndc.own(outRaw, whole = fiveGWholeBands, held = fiveGHeldBands)
                }
                // A donor whose EN-DC step fails leaves only its EN-DC combos out: outRaw stays as it was before it.
                val built = try {
                    val bands = if (wanted == null) null else RfCardEndc.DEFAULT_LTE_BANDS to RfCardEndc.DEFAULT_NR_BANDS
                    RfCardEndc.add(
                        outRaw, base.raw, raw, cardCmn(base), bands?.first, bands?.second, lowerMimo,
                        cache?.endc, card, ownEndc,
                    )
                } catch (error: IllegalArgumentException) {
                    skipped[card] = error.message.orEmpty()
                    continue
                } catch (error: IllegalStateException) {
                    skipped[card] = error.message.orEmpty()
                    continue
                }
                outRaw = built.first
                reports.add(card to built.second)
            }
            endcSummary = RfCardEndc.mergeSummaries(reports, skipped, RfCardEndc.endcCount(base.raw))
            check(rrcRecords(outRaw) == records) { "EN-DC step changed the LTE records" }
            outDat = RfCardMbn.buildDat(outRaw, base.dat[1].toInt() and 0xFF)
            val outSegment = RfCardMbn.rebuildSegment(base.parsed, mapOf(baseResPath to outDat))
            check(RfCardMbn.parseSegment(outSegment).items.first { it.path == baseResPath }.data!!.contentEquals(outDat)) {
                "MCFG segment validation failed after EN-DC"
            }
        }

        // res_twca_routes.py --nrca: the NR-CA (SA) combos go on top ([RfCardNrca]).
        var nrcaSummary: RfCardNrca.Summary? = null
        if (nrca) {
            val endcAfter = RfCardEndc.endcCount(outRaw)
            val reports = ArrayList<Pair<String, RfCardNrca.Summary>>()
            val skipped = LinkedHashMap<String, String>()
            var ownPowerClasses: Set<Int>? = null
            var ownNrca: RfCardEndc.Own? = null
            for ((index, donor) in fiveGDonors.withIndex()) {
                val (card, raw) = donor
                // A fiveGOnly card gives no record of a power class the phone's own cards never give: the ones the
                // build holds when the first of them is reached. fiveGNewBandsOnly goes by the same build.
                val powerClasses = if (index < donorCards.size) null
                else ownPowerClasses ?: RfCardNrca.powerClasses(outRaw).also {
                    ownPowerClasses = it
                    if (fiveGNewBandsOnly && RfCardNrca.hasNrca(outRaw)) ownNrca = RfCardEndc.own(outRaw, nrca = true, whole = fiveGWholeBands, held = fiveGHeldBands)
                }
                // A donor whose NR-CA step fails leaves only its NR-CA combos out: outRaw stays as it was before it.
                val built = try {
                    RfCardNrca.add(
                        outRaw, base.raw, raw, cardCmn(base), if (wanted == null) null else RfCardEndc.DEFAULT_NR_BANDS, ulCa,
                        cache?.endc, card, powerClasses, ownNrca,
                    )
                } catch (error: IllegalArgumentException) {
                    skipped[card] = error.message.orEmpty()
                    continue
                } catch (error: IllegalStateException) {
                    skipped[card] = error.message.orEmpty()
                    continue
                }
                outRaw = built.first
                reports.add(card to built.second)
            }
            nrcaSummary = RfCardNrca.mergeSummaries(reports, skipped, RfCardNrca.nrcaCount(base.raw))
            check(rrcRecords(outRaw) == records) { "NR-CA step changed the LTE records" }
            check(RfCardEndc.endcCount(outRaw) == endcAfter) { "NR-CA step changed the EN-DC records" }
            outDat = RfCardMbn.buildDat(outRaw, base.dat[1].toInt() and 0xFF)
            val outSegment = RfCardMbn.rebuildSegment(base.parsed, mapOf(baseResPath to outDat))
            check(RfCardMbn.parseSegment(outSegment).items.first { it.path == baseResPath }.data!!.contentEquals(outDat)) {
                "MCFG segment validation failed after NR-CA"
            }
        }

        val targetSummary = LinkedHashMap<String, MutableList<SubVariant>>()
        for ((m, plan) in planned.withIndex()) {
            val match = plan.match
            val finalRow = finalRows.getValue(match.field)[finalRowOf[m]]
            targetSummary.getOrPut(match.target) { mutableListOf() }.add(
                SubVariant(
                    match.recordIndex, plan.expression, sha256Hex(plan.record.bytes), match.field,
                    match.donorRow!!, finalRowOf[m], routeStatusOf[m]!!, finalRow.dropLast(1), plan.loweredBands, plan.donor.card,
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
            metadataByte = outDat[1].toInt() and 0xFF,
            rawSize = outRaw.size,
            ulCaRecords = planned.filter { it.match.status == MatchStatus.UL_CA }.map { it.record }.distinct().size,
            ulCaRouteRows = matches.count { it.status == MatchStatus.UL_CA },
            resourcesBefore = baseResources.size,
            resourcesAfter = resources.size,
            loweredRecords = planned.filter { it.loweredBands.isNotEmpty() }.map { it.record }.distinct().size,
            endc = endcSummary,
            nrca = nrcaSummary,
            addedByDonor = donorCards.associateTo(LinkedHashMap()) { donor ->
                donor.card to planned.filter { it.donor === donor }.map { it.record }.distinct().size
            },
        )
        return Result(targets, missing, dropped.values.toList(), emptyList(), summary, outDat, RfCardMbn.toEfs(outDat), outRaw, unbuilt)
    }

    /**
     * One donor's sub-variants the base card can route and [taken] (the base's and earlier donors' records) lacks, and
     * the records left out with why (res_twca_routes.py plan_donor).
     */
    private fun planDonor(
        donor: Donor,
        translator: ResourceTranslator,
        lowerMimo: Boolean,
        baseRecords: Set<ByteKey>,
        taken: Set<ByteKey>,
        qam: Map<Pair<Int, Int>, Int>,
    ): Pair<List<Planned>, Map<ByteKey, RejectedRecord>> {
        val dropped = LinkedHashMap<ByteKey, RejectedRecord>()
        val loweredRecords = HashSet<ByteKey>()
        val donorRecords = donor.records.mapNotNullTo(HashSet()) { withBaseQam(it, qam) }
        val plans = ArrayList<Pair<ByteKey, Planned>>() // the donor's record, before lowering
        for (match in donor.matches) {
            fun drop(record: ByteKey, expression: String, status: MatchStatus?, reason: String) =
                dropped.putIfAbsent(record, RejectedRecord(match.target, match.recordIndex, expression, status, match.hits, reason))
            val donorRecord = withBaseQam(match.record, qam)
            if (donorRecord == null) {
                drop(match.record, match.expression, null, "the base card has no UL QAM index for its UL class")
                continue
            }
            if (match.status != MatchStatus.UNIQUE && match.status != MatchStatus.UL_CA && match.status != MatchStatus.TX_VARIANTS) {
                drop(donorRecord, match.expression, match.status, "${match.status.label} ${match.hits.pyList()}")
                continue
            }
            if (donorRecord in baseRecords) {
                drop(donorRecord, match.expression, null, "the base card already has it")
                continue
            }
            if (donorRecord in taken) continue
            val donorRow = donor.index.rows.getValue(match.field)[match.donorRow!!]
            var descriptors = donorRow.dropLast(1).map { donor.index.descriptors[donor.index.mappings[it].first] }
            val translation = translator.translate(donorRow)
            var picks = translation.picks
            var reason = translation.reason
            var record: ByteKey = donorRecord
            var expression = match.expression
            var loweredBands = emptyList<Int>()
            // res_twca_routes.py --lower-mimo. A UL CA sub-variant is never lowered: its two TX paths would have to be
            // checked against each other.
            if (picks == null && lowerMimo && match.status == MatchStatus.UNIQUE) {
                val found = translator.lower(donorRow)
                val made = found?.let { lowerRecord(donorRecord.bytes, descriptors, it.components) }
                if (found != null && made != null) {
                    record = ByteKey(made.first)
                    descriptors = made.second
                    loweredBands = found.components.map { descriptorBand(descriptors[it]) }
                    expression = lteExpression(made.first)
                    if (record in loweredRecords || record in donorRecords || record in baseRecords || record in taken) {
                        reason = "lowered to a sub-variant that is already there"
                    } else {
                        loweredRecords.add(record)
                        picks = found.picks
                    }
                }
            }
            if (picks == null) {
                drop(donorRecord, expression, null, reason!!)
            } else {
                plans.add(donorRecord to Planned(donor, match, picks, record, expression, descriptors, loweredBands))
            }
        }
        return plans.filter { it.first !in dropped }.map { it.second } to dropped
    }

    /** A route row by what it routes (res_twca_routes.py resource_row): (descriptor, resource values) per component. */
    data class ResourceRow(val parts: List<Pair<ByteKey, List<Int>>>, val terminator: Int)

    private fun resourceRow(row: List<Int>, descriptors: List<ByteKey>, mappings: List<Pair<Int, Int>>, resources: List<List<Int>>) =
        ResourceRow(row.dropLast(1).map { mappings[it].let { (a, b) -> descriptors[a] to resources[b] } }, row.last())

    /** Python's list repr: "[414, 416]". */
    private fun List<Int>.pyList(): String = joinToString(", ", "[", "]")

    /** Appends length-delimited fields [number] right after its last occurrence (res_twca_routes.py insert_repeated_after). */
    internal fun insertRepeatedAfter(data: ByteArray, number: Int, payloads: List<ByteArray>): ByteArray {
        val entries = protobufFields(data).filter { it.number == number }
        if (entries.isEmpty()) throw IllegalArgumentException("field $number not found")
        val position = entries.last().end
        val encoded = concat(payloads.map { encodeVarint((number.toLong() shl 3) or 2) + encodeVarint(it.size.toLong()) + it })
        return data.copyOfRange(0, position) + encoded + data.copyOfRange(position, data.size)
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
