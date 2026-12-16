package im.hiroki.rfcardstudio.nvbk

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
        /** The patched dynamic image; null when none of its files changes. */
        val dynamic: ByteArray?,
        /** The patched static image; null when none of its files changes. */
        val static: ByteArray?,
        /** The static RF id the phone uses. */
        val rfid: Int?,
        /** Item -> the calibration file the modem will restore (only the changed ones). */
        val files: Map<Int, ByteArray>,
        /** Which items come from the dynamic backup. */
        val dynamicItems: Set<Int>,
    )

    /**
     * The static backup's RF id whose calibration files are the ones in EFS ([efs]: item -> bytes): the modem restored
     * that variant at its last start. Null when none or more than one matches.
     */
    fun staticRfid(static: ByteArray, dynamic: ByteArray, efs: Map<Int, ByteArray>, twins: Map<Int, Int>? = null): Int? {
        val rfids = OemNvbk.rfids(static).distinct()
        val stock = rfids.filter { rfid ->
            val items = staticItems(static, dynamic, rfid)
            items.isNotEmpty() && items.all { (item, data) -> efs[item]?.contentEquals(data) == true }
        }
        if (stock.isNotEmpty() || twins == null) return stock.singleOrNull()
        // With the twins' calibration served, EFS holds the variant's files with the twins added.
        val twinned = rfids.filter { rfid ->
            val items = staticItems(static, dynamic, rfid)
            val built = runCatching { RfnvTwinCal.build(items, twins) }.getOrNull() ?: return@filter false
            items.isNotEmpty() && built.isNotEmpty() && items.all { (item, data) ->
                val have = efs[item] ?: return@all false
                sameCalibration(have, built[item] ?: data)
            }
        }
        return twinned.singleOrNull()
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
     * be null when the phone has none; [rfid] is its variant ([staticRfid]).
     */
    fun plan(dynamic: ByteArray, static: ByteArray?, rfid: Int?, twins: Map<Int, Int>): Plan {
        val dynamicItems = OemNvbk.rfnvItems(dynamic, null)
        val staticItems = if (static != null && rfid != null) staticItems(static, dynamic, rfid) else emptyMap()
        val built = RfnvTwinCal.build(dynamicItems + staticItems, twins)
        if (built.isEmpty()) throw Refused("no calibration file in the backups holds the paths ${twins.keys.sorted()}")
        fun changes(items: Map<Int, ByteArray>) = built.filterKeys { it in items }.mapValues { items.getValue(it.key) to it.value }
        val dynamicChanges = changes(dynamicItems)
        val staticChanges = changes(staticItems)
        return Plan(
            dynamic = if (dynamicChanges.isEmpty()) null else OemNvbk.patch(dynamic, dynamicChanges),
            static = if (staticChanges.isEmpty()) null else OemNvbk.patch(static!!, staticChanges, rfid),
            rfid = rfid,
            files = built,
            dynamicItems = dynamicChanges.keys,
        )
    }
}
