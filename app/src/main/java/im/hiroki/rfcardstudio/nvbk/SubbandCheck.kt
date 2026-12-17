package im.hiroki.rfcardstudio.nvbk

import im.hiroki.rfcardstudio.rfcard.RfCardMbn
import im.hiroki.rfcardstudio.rfcard.RfCardSubband
import im.hiroki.rfcardstudio.rfcard.RfCardZlib

/**
 * Whether the B28 / n28 sub-bands can be added on this phone, found out from the phone alone: which other card has its
 * front end, which NV backup holds which calibration, and the twins' calibration built in memory ([SubbandCal]). It
 * writes nothing. Nothing in it is particular to a phone model, and [NvbkModule] is installed only from a [Report] with
 * every condition met.
 *
 * [Report.data] is what a person can send back: formats, item numbers, counts and path numbers, never calibration
 * values, images or their hashes (a phone's own calibration would be told by its hash).
 */
object SubbandCheck {
    /** A backup image as read off the phone, or why it could not be. */
    class Image(val device: String?, val bytes: ByteArray?, val error: String?)

    class Inputs(
        /** Label -> value, in order. */
        val phone: Map<String, String?>,
        /** The card the scan names. */
        val card: String,
        /** Card -> its MBN, every card of the phone. */
        val cards: Map<String, ByteArray>,
        val ksud: Boolean,
        /** Null when the phone has no such partition. */
        val dynamic: Image?,
        val static: Image?,
        /** An EFS /nv/item_files/rfnv file, null when it is not there. */
        val efs: (Int) -> ByteArray?,
        /** EFS's [BandRange.PATH], null when it is not there. */
        val bandRange: ByteArray? = null,
    )

    enum class Verdict {
        /** Every condition is met, the build in memory included. */
        READY,

        /** The card splits B28 and n28 itself; there is nothing to add. */
        NOT_NEEDED,

        /** Something stops it: see [Report.blockers]. */
        BLOCKED,
    }

    class Report(
        val verdict: Verdict,
        val blockers: List<String>,
        /** The report as nested maps, lists, strings, numbers and booleans. */
        val data: Map<String, Any?>,
        val source: RfCardSubband.Source?,
        /** What to install; null unless [verdict] is READY. */
        val plan: SubbandCal.Plan?,
    )

    private const val FORMAT = 1

    fun inspect(inputs: Inputs): Report {
        val blockers = mutableListOf<String>()
        val data = linkedMapOf<String, Any?>("format" to "rfcard-studio-subband-check", "version" to FORMAT, "phone" to inputs.phone)

        // The card, and the card its split is taken from.
        val cmn = runCatching {
            val dats = RfCardMbn.rfcardDats(inputs.cards.getValue(inputs.card))
            RfCardZlib.decompress(dats.first { it.name.endsWith("_cmn.dat") }.efs, 5)
        }
        val split = cmn.mapCatching { RfCardSubband.splitBands(it) }
        val paths = cmn.mapCatching { RfCardSubband.b28Paths(it) }.getOrDefault(emptyMap())
        val notNeeded = split.getOrNull()?.keys?.any { it in RfCardSubband.SUPPORTED } == true
        val tries = if (notNeeded || split.isFailure) emptyMap() else RfCardSubband.tryDonors(inputs.card, inputs.cards)
        val source = RfCardSubband.choose(inputs.card, tries)
        data["card"] = linkedMapOf(
            "id" to inputs.card,
            "splits" to (split.getOrNull()?.entries?.associate { RfCardSubband.bandName(it.key) to it.value } ?: "unreadable: ${split.exceptionOrNull()?.message}"),
            "b28_paths" to paths.entries.associate { (path, techs) -> "$path" to techs.map(::techName) },
            "donor" to source?.donor,
            "donor_same_front_end" to source?.sameFrontEnd,
            "donors" to tries.mapValues { (_, result) ->
                result.fold({ s -> mapOf("fits" to true, "same_chains" to s.cmn.report.count { it.sameChain }, "paths" to s.cmn.report.size, "shared_paths" to s.sharedPaths, "all_paths" to s.paths) },
                    { mapOf("fits" to false, "why" to (it.message ?: it.javaClass.simpleName)) })
            },
        )
        when {
            split.isFailure -> blockers += "card ${inputs.card}: the cmn does not read (${split.exceptionOrNull()?.message})"
            notNeeded -> Unit
            source == null -> blockers += "no other card's B28 / n28 split fits card ${inputs.card}"
            !source.sameFrontEnd -> blockers += "only cards of another front end fit card ${inputs.card} (${source.donor}: " +
                "${source.cmn.report.count { it.sameChain }} of ${source.cmn.report.size} B28 / n28 paths alike, ${source.sharedPaths} of ${source.paths} in all)"
        }

        // The backups and what the modem made of them.
        data["kernelsu"] = inputs.ksud
        if (!inputs.ksud) blockers += "no KernelSU (/data/adb/ksud)"
        val (dynamic, dynamicData) = image(inputs.dynamic)
        val (static, staticData) = image(inputs.static)
        if (dynamic == null) blockers += "dynamic NV backup (oplusdycnvbk): ${dynamicData["state"]}"
        if (inputs.static != null && static == null) blockers += "static NV backup (oplusstanvbk): ${staticData["state"]}"

        val items = listOfNotNull(dynamic, static).flatMap { image -> OemNvbk.subFiles(image).flatMap { sf -> sf.records.filter { calibration(it) != null }.map { it.item } } }
        val efs = items.distinct().sorted().mapNotNull { item -> inputs.efs(item)?.let { item to it } }.toMap()
        val twins = source?.cmn?.twins
        var rfid: Int? = null
        if (dynamic != null && static != null) {
            val variants = SubbandCal.staticVariants(static, dynamic)
            rfid = SubbandCal.staticRfid(static, dynamic, efs) ?: twins?.let { SubbandCal.staticRfid(static, dynamic, efs, it) }
            staticData["rf_in_use"] = rfid
            if (rfid == null && variants.isNotEmpty()) blockers += "the calibration in EFS is not that of one of the static backup's variants $variants"
        }
        data["nvbk"] = linkedMapOf("dynamic" to dynamicData, "static" to staticData)
        // Not a blocker: where the backups hold the limit the build takes it out, and elsewhere this says why 28B stays silent.
        fun limits(image: ByteArray?) = image?.let { BandRange.limits(it, setOfNotNull(rfid, SubbandCal.COMMON)) }.orEmpty().map { "${it.first}-${it.last}" }
        data["b28_limit"] = linkedMapOf("efs" to BandRange.limit(inputs.bandRange)?.let { "${it.first}-${it.last}" }, "dynamic" to limits(dynamic), "static" to limits(static))

        // The build, in memory.
        var plan: SubbandCal.Plan? = null
        if (source != null && twins != null && dynamic != null) {
            val simulation = linkedMapOf<String, Any?>()
            try {
                plan = SubbandCal.plan(dynamic, static, rfid, twins)
                val stock = OemNvbk.rfnvItems(dynamic, null) +
                    (if (static != null && rfid != null) SubbandCal.staticItems(static, dynamic, rfid) else emptyMap())
                val coverage = SubbandCal.coverage(stock, paths)
                for ((path, techs) in coverage) for ((tech, files) in techs) {
                    if (files.isEmpty()) blockers += "path $path has no ${techName(tech)} band 28 calibration in the backups for its twin"
                }
                val notRestored = SubbandCal.notRestored(dynamic, plan, efs)
                if (notRestored.isNotEmpty()) blockers += "EFS does not hold the dynamic backup's $notRestored: the modem may not restore from it"
                simulation["ok"] = true
                simulation["twins"] = source.cmn.report.map {
                    linkedMapOf("path" to it.path, "twin" to it.twin, "donor_path" to it.donor, "donor_twin" to it.donorTwin, "same_chain" to it.sameChain,
                        "calibration" to coverage[it.path].orEmpty().entries.associate { (tech, files) -> techName(tech) to files })
                }
                simulation["items"] = plan.files.entries.sortedBy { it.key }.map { (item, bytes) ->
                    linkedMapOf("item" to item, "backup" to if (item in plan.dynamicItems) "dynamic" else "static", "nodes" to nodes(stock[item]), "nodes_after" to nodes(bytes))
                }
                simulation["room"] = listOf("dynamic" to (dynamic to plan.dynamic), "static" to (static to plan.static)).flatMap { (name, pair) ->
                    val (before, after) = pair
                    if (before == null || after == null) emptyList()
                    else OemNvbk.subFiles(before).zip(OemNvbk.subFiles(after)).filter { (a, b) -> !a.raw.contentEquals(b.raw) }
                        .map { (a, b) -> linkedMapOf("backup" to name, "rf" to a.rfid, "has" to a.raw.size, "used" to a.used, "used_after" to b.used) }
                }
            } catch (failure: RuntimeException) {
                simulation["ok"] = false
                simulation["why"] = failure.message ?: failure.javaClass.simpleName
                blockers += "building the calibration: ${simulation["why"]}"
            }
            data["simulation"] = simulation
        }
        data["efs"] = items.distinct().sorted().map { item ->
            val have = efs[item]
            linkedMapOf("item" to item, "nodes" to nodes(have), "holds" to holds(item, have, dynamic, static, rfid, plan))
        }

        val verdict = if (notNeeded) Verdict.NOT_NEEDED else if (blockers.isEmpty() && plan != null) Verdict.READY else Verdict.BLOCKED
        val head = linkedMapOf<String, Any?>("format" to data.remove("format"), "version" to data.remove("version"), "verdict" to verdict.name, "blockers" to blockers)
        return Report(verdict, blockers, head + data, source, plan.takeIf { verdict == Verdict.READY })
    }

    private fun techName(tech: Int) = if (tech == RfCardSubband.NR) "NR" else "LTE"

    /** Which backup an EFS file is from, by its calibration. */
    private fun holds(item: Int, have: ByteArray?, dynamic: ByteArray?, static: ByteArray?, rfid: Int?, plan: SubbandCal.Plan?): String {
        if (have == null) return "missing"
        val of = listOfNotNull(
            dynamic?.let { "dynamic" to OemNvbk.rfnvItems(it, null)[item] },
            if (static != null && rfid != null) "static RF $rfid" to OemNvbk.rfnvItems(static, rfid)[item] else null,
        )
        of.firstOrNull { (_, data) -> data != null && SubbandCal.sameCalibration(have, data) }?.let { return it.first }
        return if (plan?.files?.get(item)?.let { SubbandCal.sameCalibration(have, it) } == true) "the build" else "something else"
    }

    /** An image's bytes when it is a whole OEMNVBK image, and its layout. */
    private fun image(image: Image?): Pair<ByteArray?, LinkedHashMap<String, Any?>> {
        fun state(text: String) = null to linkedMapOf<String, Any?>("state" to text)
        if (image == null) return state("no partition")
        val bytes = image.bytes ?: return state("unreadable: ${image.error}")
        if (!OemNvbk.isImage(bytes)) return state("not an OEMNVBK image")
        val subs = try {
            OemNvbk.subFiles(bytes)
        } catch (failure: RuntimeException) {
            return state("does not parse: ${failure.message}")
        }
        return bytes to linkedMapOf(
            "state" to "ok",
            "size" to bytes.size,
            "sub_files" to subs.map { sf ->
                linkedMapOf(
                    "rf" to sf.rfid, "records" to sf.count, "has" to sf.raw.size, "used" to sf.used,
                    "record_kinds" to sf.records.groupingBy { "0x%02x".format(it.kind) }.eachCount().toSortedMap(),
                    "calibration" to sf.records.mapNotNull { rec -> calibration(rec)?.let { tree(rec.item, it) } },
                )
            },
        )
    }

    /** A calibration file's shape: how many nodes of which type, and which paths it has band 28 for. */
    private fun tree(item: Int, data: ByteArray): Map<String, Any?> {
        val nodes = runCatching { RfnvTwinCal.read(data) }
        val read = nodes.getOrNull() ?: return mapOf("item" to item, "unreadable" to (nodes.exceptionOrNull()?.message ?: "another VTNV version"))
        return linkedMapOf(
            "item" to item, "nodes" to read.size,
            "node_types" to read.groupingBy { it.type }.eachCount().toSortedMap().mapKeys { "0x%x".format(it.key) },
            "b28_paths" to RfnvTwinCal.pathBands(read).filterValues { bands -> bands.any { it.second == RfnvTwinCal.TREE_BAND_28 } }.keys.sorted(),
        )
    }

    private fun calibration(record: OemNvbk.Record): ByteArray? = OemNvbk.itemData(record)?.takeIf(RfnvTwinCal::isVtnv)

    private fun nodes(data: ByteArray?): Int? = data?.let { runCatching { RfnvTwinCal.read(it) }.getOrNull()?.size }
}
