package im.hiroki.rfcardstudio.nvbk

import im.hiroki.rfcardstudio.rfcard.RfCardMbn
import im.hiroki.rfcardstudio.rfcard.RfCardSubband
import im.hiroki.rfcardstudio.rfcard.RfCardZlib

/**
 * A read-only look at whether the B28 / n28 sub-band route would work on a phone it has not been tried on (only the
 * China OnePlus 13, PJZ110, has been). It reads what [SubbandCal] and [NvbkModule] would build from, does the build in
 * memory, and writes nothing: no module, no partition, no EFS file. The report is plain text for a person to send back;
 * it names sizes, counts and hashes, never the calibration itself.
 */
object SubbandCheck {
    /** A backup image as read off the phone, or why it could not be. */
    class Image(val device: String?, val bytes: ByteArray?, val error: String?)

    class Inputs(
        /** Label -> value, in order. */
        val device: List<Pair<String, String?>>,
        /** The card the scan names. */
        val card: String,
        /** Card -> its MBN, every card of the phone. */
        val cards: Map<String, ByteArray>,
        val ksud: Boolean,
        /** /sys/kernel/security/lsm. */
        val lsm: String?,
        /** The by-name links of the NV backup partitions (ls -l). */
        val links: String,
        val dynamic: Image?,
        val static: Image?,
        /** An EFS /nv/item_files/rfnv file, null when it is not there. */
        val efs: (Int) -> ByteArray?,
    )

    enum class Verdict {
        /** Every step went through, the build in memory included. */
        LOOKS_POSSIBLE,

        /** The card splits B28 and n28 itself; there is nothing to add. */
        NOT_NEEDED,

        /** Something stops it: see [Report.blockers]. */
        BLOCKED,
    }

    class Report(val verdict: Verdict, val blockers: List<String>, val text: String)

    fun inspect(inputs: Inputs): Report {
        val out = StringBuilder()
        val blockers = mutableListOf<String>()
        fun line(text: String = "") = out.appendLine(text)
        fun section(title: String) = line().also { line("== $title") }

        line("RFCard Studio sub-band check (read-only; nothing was written)")
        section("phone")
        for ((label, value) in inputs.device) line("$label: ${value ?: "-"}")

        section("card ${inputs.card}")
        var notNeeded = false
        val own = runCatching {
            val dats = RfCardMbn.rfcardDats(inputs.cards.getValue(inputs.card))
            RfCardSubband.splitBands(RfCardZlib.decompress(dats.first { it.name.endsWith("_cmn.dat") }.efs, 5))
        }
        own.onSuccess { split ->
            line("own split: ${if (split.isEmpty()) "none" else split.entries.joinToString { "${RfCardSubband.bandName(it.key)} ${it.value}" }}")
            if (split.keys.containsAll(RfCardSubband.SUPPORTED)) notNeeded = true
        }.onFailure { line("own split: unreadable (${it.message})") }
        val tries = RfCardSubband.tryDonors(inputs.card, inputs.cards)
        val source = tries.values.firstNotNullOfOrNull { it.getOrNull() }
        line("donors tried: ${tries.size}")
        for ((donor, result) in tries) {
            result.onSuccess { line("  $donor: takes; twins ${it.cmn.twins.entries.joinToString { e -> "${e.key}->${e.value}" }}") }
                .onFailure { line("  $donor: ${it.message ?: it.javaClass.simpleName}") }
        }
        if (notNeeded) line("=> the card splits B28 and n28 itself")
        else if (source == null) blockers += "no other card's B28 / n28 split fits card ${inputs.card}"
        else line("=> donor ${source.donor}")

        section("module")
        line("KernelSU (ksud): ${if (inputs.ksud) "yes" else "no"}")
        line("LSM: ${inputs.lsm ?: "-"}")
        if (!inputs.ksud) blockers += "no KernelSU (/data/adb/ksud)"
        line("links:")
        inputs.links.lines().filter { it.isNotBlank() }.ifEmpty { listOf("(none)") }.forEach { line("  ${it.trim()}") }

        val dynamic = image("dynamic (oplusdycnvbk)", inputs.dynamic, ::line, ::section)
        val static = image("static (oplusstanvbk)", inputs.static, ::line, ::section)
        if (dynamic == null) blockers += "no readable OEMNVBK dynamic backup (oplusdycnvbk)"

        section("EFS ${NvbkModule.RFNV}")
        // Every variant of static holds its own copy of an item, so the items are gathered per sub-file.
        val items = listOfNotNull(dynamic, static).flatMap { image ->
            runCatching { OemNvbk.subFiles(image).flatMap { sf -> sf.records.filter { calibration(it) != null }.map { it.item } } }.getOrDefault(emptyList())
        }.toSortedSet()
        val efs = items.mapNotNull { item -> inputs.efs(item)?.let { item to it } }.toMap()
        for (item in items) {
            val data = efs[item]
            line("  %08d: ".format(item) + if (data == null) "missing" else "${data.size} B, ${nodes(data)}, ${OemNvbk.hex(OemNvbk.sha256(data)).take(8)}")
        }
        var rfid: Int? = null
        if (dynamic != null && static != null) {
            rfid = runCatching {
                SubbandCal.staticRfid(static, dynamic, efs) ?: source?.let { SubbandCal.staticRfid(static, dynamic, efs, it.cmn.twins) }
            }.getOrNull()
            val variants = runCatching { OemNvbk.rfids(static).distinct() }.getOrDefault(emptyList())
            line("static variant in use: ${rfid ?: "none matches"} (variants $variants)")
            if (rfid == null) blockers += "the calibration in EFS matches none of the static backup's variants $variants"
        }

        if (!notNeeded && source != null && dynamic != null) {
            section("build in memory (not installed)")
            runCatching { SubbandCal.plan(dynamic, static?.takeIf { rfid != null }, rfid, source.cmn.twins) }
                .onSuccess { plan ->
                    line("twins: ${source.cmn.twins.entries.joinToString { "${it.key}->${it.value}" }}")
                    line("files with twin calibration: ${plan.files.keys.sorted().joinToString()}")
                    line("  from dynamic: ${plan.dynamicItems.sorted().joinToString().ifEmpty { "-" }}")
                    line("  from static RF $rfid: ${(plan.files.keys - plan.dynamicItems).sorted().joinToString().ifEmpty { "-" }}")
                    plan.dynamic?.let { line("dynamic image: ${it.size} B, ${OemNvbk.hex(OemNvbk.sha256(it)).take(8)}") }
                    plan.static?.let { line("static image: ${it.size} B, ${OemNvbk.hex(OemNvbk.sha256(it)).take(8)}") }
                }
                .onFailure { blockers += "building the calibration: ${it.message ?: it.javaClass.simpleName}" }
        }

        val verdict = when {
            notNeeded -> Verdict.NOT_NEEDED
            blockers.isEmpty() -> Verdict.LOOKS_POSSIBLE
            else -> Verdict.BLOCKED
        }
        section("verdict: $verdict")
        blockers.forEach { line("- $it") }
        return Report(verdict, blockers, out.toString())
    }

    /** Lists an image's sub-files and calibration files; null when it is missing or not an OEMNVBK image. */
    private fun image(title: String, image: Image?, line: (String) -> Unit, section: (String) -> Unit): ByteArray? {
        section(title)
        if (image == null) return null.also { line("not there") }
        image.device?.let { line("device: $it") }
        val bytes = image.bytes ?: return null.also { line("unreadable: ${image.error}") }
        line("${bytes.size} B, sha256 ${OemNvbk.hex(OemNvbk.sha256(bytes)).take(16)}")
        if (!OemNvbk.isImage(bytes)) return null.also { line("not an OEMNVBK image (starts ${OemNvbk.hex(bytes.copyOf(16))})") }
        val subs = runCatching { OemNvbk.subFiles(bytes) }.getOrElse { return null.also { _ -> line("does not parse: ${it.message}") } }
        for (sf in subs) {
            val vtnv = sf.records.mapNotNull { rec -> calibration(rec)?.let { rec.item to it } }
            line("  sub-file ${sf.index}: RF ${sf.rfid}, ${sf.count} records, ${sf.sectors} sectors; calibration files: " +
                vtnv.joinToString { (item, data) -> "$item (${nodes(data)})" }.ifEmpty { "-" })
        }
        return bytes
    }

    private fun calibration(record: OemNvbk.Record): ByteArray? = OemNvbk.itemData(record)?.takeIf(RfnvTwinCal::isVtnv)

    private fun nodes(data: ByteArray): String =
        if (!RfnvTwinCal.isVtnv(data)) "not VTNV" else RfnvTwinCal.read(data)?.let { "${it.size} nodes" } ?: "VTNV, does not parse"
}
