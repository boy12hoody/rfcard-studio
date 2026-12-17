package im.hiroki.rfcardstudio.nvbk

import im.hiroki.rfcardstudio.rfcard.RfCardSubband

/**
 * Calibration for the sub-band twin paths, the way the modem takes it: at every start it restores the RFNV files of
 * `/nv/item_files/rfnv` from the OPLUS NV backups (dynamic: one sub-file, RF id 0xFF; static: one sub-file per RF
 * variant) and reads those, so a file written to EFS alone is undone at the next start (qcom-rfcard-efs-override
 * docs/findings.md, 2026-12-16/17). The plan here builds the twins' calibration from the backups' own copies and
 * patches the backups; [NvbkModule] serves the patched images to the modem.
 *
 * Both backups can hold an item: static's RF 3 on the OnePlus 13 has older copies of 29618, 29620, 29622, 30008 and
 * 30016, and EFS holds dynamic's after every start (the 2026-12-17 boot restored dynamic's patched copies of all five
 * with static's left stock). So the dynamic copy is the one the modem keeps: such items are patched there only, and
 * only the static items dynamic does not hold tell the variant apart.
 */
object SubbandCal {
    class Refused(message: String) : IllegalArgumentException(message)

    class Plan(
        /** The patched dynamic image; null when nothing in it changes. */
        val dynamic: ByteArray?,
        /** The patched static image; null when nothing in it changes. */
        val static: ByteArray?,
        /** The static RF id the phone uses. */
        val rfid: Int?,
        /** Item -> the calibration file the modem will restore (only the changed ones). */
        val files: Map<Int, ByteArray>,
        /** Which items come from the dynamic backup. */
        val dynamicItems: Set<Int>,
        /** The limit on B28 ([BandRange]) the backups held, taken out of the images here; null when they hold none. */
        val lifted: BandRange.Entry? = null,
    )

    /** The RF id of sub-files every variant shares. */
    const val COMMON = 0xFF

    /** The static backup's RF variants that hold calibration of their own, which the dynamic one does not. */
    fun staticVariants(static: ByteArray, dynamic: ByteArray): List<Int> {
        val rfids = OemNvbk.rfids(static).distinct()
        return rfids.filter { (it != COMMON || rfids.size == 1) && staticItems(static, dynamic, it).isNotEmpty() }
    }

    /**
     * The static backup's RF id whose calibration files are the ones in EFS ([efs]: item -> bytes): the modem restored
     * that variant at its last start. Null when none or more than one matches.
     */
    fun staticRfid(static: ByteArray, dynamic: ByteArray, efs: Map<Int, ByteArray>, twins: Map<Int, Int>? = null): Int? {
        val rfids = staticVariants(static, dynamic)
        val stock = rfids.filter { rfid -> staticItems(static, dynamic, rfid).all { (item, data) -> efs[item]?.contentEquals(data) == true } }
        if (stock.isNotEmpty() || twins == null) return stock.singleOrNull()
        // With the twins' calibration served, EFS holds the variant's files with the twins added.
        val twinned = rfids.filter { rfid ->
            val items = staticItems(static, dynamic, rfid)
            val built = runCatching { RfnvTwinCal.build(items, twins) }.getOrNull() ?: return@filter false
            built.isNotEmpty() && items.all { (item, data) -> efs[item]?.let { sameCalibration(it, built[item] ?: data) } == true }
        }
        return twinned.singleOrNull()
    }

    /**
     * The dynamic items of [plan] whose EFS file is neither the backup's nor the built one: for those, the modem did not
     * restore what the backup holds, and serving a patched backup would not give it the twins' calibration.
     */
    fun notRestored(dynamic: ByteArray, plan: Plan, efs: Map<Int, ByteArray>): List<Int> {
        val stock = OemNvbk.rfnvItems(dynamic, null)
        return plan.dynamicItems.filter { item ->
            val have = efs[item] ?: return@filter true
            !sameCalibration(have, stock.getValue(item)) && !sameCalibration(have, plan.files.getValue(item))
        }
    }

    /**
     * Path -> (cmn technology -> the files of [files] that calibrate it for B28 / n28), for the B28 / n28 [paths] of a
     * card ([RfCardSubband.b28Paths]). A path with an empty list on a technology it serves would leave its twin without.
     */
    fun coverage(files: Map<Int, ByteArray>, paths: Map<Int, Set<Int>>): Map<Int, Map<Int, List<Int>>> {
        val bands = files.mapValues { (_, data) -> RfnvTwinCal.read(data)?.let(RfnvTwinCal::pathBands).orEmpty() }
        return paths.mapValues { (path, techs) ->
            techs.associateWith { tech ->
                val key = (if (tech == RfCardSubband.NR) RfnvTwinCal.TREE_NR else RfnvTwinCal.TREE_LTE) to RfnvTwinCal.TREE_BAND_28
                bands.filterValues { key in it[path].orEmpty() }.keys.sorted()
            }
        }
    }

    /** The same bytes, or the same calibration nodes (zlib output differs between builds of zlib). */
    fun sameCalibration(a: ByteArray, b: ByteArray): Boolean {
        if (a.contentEquals(b)) return true
        val x = runCatching { RfnvTwinCal.read(a) }.getOrNull() ?: return false
        val y = runCatching { RfnvTwinCal.read(b) }.getOrNull() ?: return false
        return x.size == y.size && x.zip(y).all { (m, n) -> m.id == n.id && m.same(n) }
    }

    /** The calibration files the static backup holds for [rfid] that the dynamic one does not (item -> bytes). */
    fun staticItems(static: ByteArray, dynamic: ByteArray, rfid: Int): Map<Int, ByteArray> {
        val dynamicItems = OemNvbk.rfnvItems(dynamic, null).keys
        return OemNvbk.rfnvItems(static, rfid).filterKeys { it !in dynamicItems }
    }

    /**
     * Builds the twins' calibration ([twins]: base path -> twin path) from the backups and patches them. [static] may
     * be null when the phone has none; [rfid] is its variant ([staticRfid]). A limit on B28 in what the backups restore
     * goes too: with 28: 9210-9510 the modem never searches sub-band 1, the half the twins are for.
     */
    fun plan(dynamic: ByteArray, static: ByteArray?, rfid: Int?, twins: Map<Int, Int>): Plan {
        val dynamicItems = OemNvbk.rfnvItems(dynamic, null)
        // The phone's variant, and what every variant shares.
        val staticParts = if (static == null) emptyMap() else listOfNotNull(rfid, COMMON).distinct().associateWith { staticItems(static, dynamic, it) }
            .filterValues { it.isNotEmpty() }
        val staticItems = staticParts.values.fold(emptyMap<Int, ByteArray>()) { all, part ->
            (all.keys intersect part.keys).let { if (it.isNotEmpty()) throw Refused("static holds $it for RF $rfid and for every variant") }
            all + part
        }
        val built = RfnvTwinCal.build(dynamicItems + staticItems, twins)
        if (built.isEmpty()) throw Refused("no calibration file in the backups holds the paths ${twins.keys.sorted()}")
        fun changes(items: Map<Int, ByteArray>) = built.filterKeys { it in items }.mapValues { items.getValue(it.key) to it.value }
        val dynamicChanges = changes(dynamicItems)
        val staticChanges = staticParts.mapValues { changes(it.value) }.filterValues { it.isNotEmpty() }
        val dynamicCal = if (dynamicChanges.isEmpty()) null else OemNvbk.patch(dynamic, dynamicChanges)
        val staticCal = if (staticChanges.isEmpty()) null else staticChanges.entries.fold(static!!) { image, (id, part) -> OemNvbk.patch(image, part, id) }
        val rfids = setOfNotNull(rfid, COMMON)
        return Plan(
            dynamic = BandRange.lift(dynamicCal ?: dynamic, rfids) ?: dynamicCal,
            static = (staticCal ?: static)?.let { BandRange.lift(it, rfids) } ?: staticCal,
            rfid = rfid,
            files = built,
            dynamicItems = dynamicChanges.keys,
            lifted = listOfNotNull(dynamic, static).firstNotNullOfOrNull { BandRange.limits(it, rfids).firstOrNull() },
        )
    }
}
