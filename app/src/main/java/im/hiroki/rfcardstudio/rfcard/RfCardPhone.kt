package im.hiroki.rfcardstudio.rfcard

import im.hiroki.rfcardstudio.modem.RootShell
import im.hiroki.rfcardstudio.modem.StudioError
import java.util.Base64

/**
 * The phone's RF card MBNs, read as root. On the OnePlus 13 (SM8750) the 43 cards are
 * `rf_config_XXXX_0_0.mbn` under [CARD_DIR] in the mounted modem partition (qcom-rfcard-efs-override
 * docs/findings.md §1). Xiaomi's SM8850 phones have the same folder in a partition of its own, mounted elsewhere
 * ([FIRMWARE_ROOTS]). Other phones may keep them in another folder, so a miss there searches both mounts.
 *
 * SM8975 (OnePlus 16) names them with a version, `rf_config_0601_0_0_0170.mbn`, and ships some cards in two
 * (0650, 0651 and 0660 as _0170 and _0173 in PYB110_16.0). Both go to the same `/rfc/0650_0_res.dat`. In that
 * firmware one of the two is always a stub without a route or a combo (the other boards' layout, the mcfg_hw
 * `rfs_config` folders suggest), so the card is the version that has combos ([pickVersion]).
 */
object RfCardPhone {

    /** The RF cards' folder in the partition with the modem's files (findings.md §1), below one of [FIRMWARE_ROOTS]. */
    const val CARD_DIR = "image/modem_pr/mcfg/configs/mcfg_ddr/rf"

    /**
     * Where the partition with the modem's files is mounted. On myron (POCO F8 Ultra / Redmi K90 Pro Max, SM8850)
     * /vendor/firmware_mnt is `modem`, which has no RF card, and the cards are in `modemfirmware` on
     * /vendor/modem_firmware (its vendor fstab.qcom, OS3.0.1.0.WPMTWXM).
     */
    val FIRMWARE_ROOTS = listOf("/vendor/firmware_mnt", "/vendor/modem_firmware")

    /**
     * Lists [names] in [dir] of every mount, or, when none has any there, what find's [test] gives below the mounts.
     * One path a line.
     */
    fun listScript(dir: String, names: String, test: String): String {
        val found = "found=\$(ls ${FIRMWARE_ROOTS.joinToString(" ") { "$it/$dir/$names" }} 2>/dev/null)"
        return "$found; if [ -n \"\$found\" ]; then echo \"\$found\"; else find ${FIRMWARE_ROOTS.joinToString(" ")} $test 2>/dev/null; fi"
    }

    /**
     * `rf_config_XXXX_0_0.mbn` → "XXXX" (res_twca_routes.py base_card_id: `name[10:14]`), and on SM8975
     * `rf_config_XXXX_0_0_VVVV.mbn` → "XXXX" in version "VVVV".
     */
    private val CARD_FILE = Regex("""(?:^|/)rf_config_(\d{4})_0_0(?:_(\d{4}))?\.mbn$""")

    /** The modem writes it when it scans its RF buses at start; its header names the card in use. */
    const val SCAN_PATH = "/rfc/rffe_scan/rffe_scan.dat"

    /** The card id an MBN file name carries, or null when it is not an RF card MBN. */
    fun cardOf(path: String): String? = CARD_FILE.find(path.trim())?.groupValues?.get(1)

    /** The version an SM8975 card file name carries ("0173"); "" for an unversioned name, null for no card file. */
    fun versionOf(path: String): String? = CARD_FILE.find(path.trim())?.groupValues?.get(2)

    /** LTE CA combos of a card MBN; -1 when it cannot be read. */
    private fun comboCount(mbn: ByteArray): Int = runCatching { readCard(mbn).records.size }.getOrDefault(-1)

    /**
     * Of one card's files (path → bytes), the one the modem uses: the only one, or the one with the most LTE CA combos,
     * then the highest version. On PYB110_16.0 a card in two versions always has one without any combo or route.
     */
    fun pickVersion(files: Map<String, ByteArray>): String {
        require(files.isNotEmpty()) { "no card file" }
        if (files.size == 1) return files.keys.single()
        val combos = files.mapValues { comboCount(it.value) }
        return files.keys.sortedWith(
            compareByDescending<String> { combos.getValue(it) }.thenByDescending { versionOf(it).orEmpty() },
        ).first()
    }

    /** Card id → its files from a list of paths, versions sorted. */
    fun versions(paths: Collection<String>): Map<String, List<String>> {
        val out = sortedMapOf<String, MutableList<String>>()
        for (path in paths) {
            val card = cardOf(path) ?: continue
            out.getOrPut(card) { mutableListOf() }.add(path)
        }
        return out.mapValues { (_, list) -> list.sortedBy { versionOf(it).orEmpty() } }
    }

    /**
     * Card id → its file, from card files on disk or read off the phone (path → bytes): [pickVersion] where a card has
     * more than one.
     */
    fun pick(files: Map<String, ByteArray>): Map<String, String> =
        versions(files.keys).mapValues { (_, paths) -> if (paths.size == 1) paths[0] else pickVersion(paths.associateWith { files.getValue(it) }) }

    /** The card number of rffe_scan.dat ([RfCardRffe.Scan.card]: 542) as the MBN names it: "0542". */
    fun cardId(card: Long): String = "%04d".format(card)

    /** The EFS files the modem reads instead of the MBN's (findings.md §2): both must be there. */
    fun resPath(card: String) = "/rfc/${card}_0_res.dat"
    fun cmnPath(card: String) = "/rfc/${card}_0_cmn.dat"

    /**
     * Card id → MBN paths from a listing (one path a line). Of the same file name in two folders the first wins; the
     * versions of one card are all kept, sorted.
     */
    fun parseListing(text: String): Map<String, List<String>> {
        val names = LinkedHashMap<String, String>()
        for (line in text.lineSequence()) {
            val path = line.trim()
            if (cardOf(path) == null) continue
            names.putIfAbsent(path.substringAfterLast('/'), path)
        }
        return versions(names.values)
    }

    /** "path base64" lines (the shell's `echo "$f $(base64 -w0 $f)"`) → path → bytes; empty files are skipped. */
    fun parseDump(text: String): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        for (line in text.lineSequence()) {
            val space = line.indexOf(' ')
            if (space <= 0) continue
            val encoded = line.substring(space + 1).trim()
            if (encoded.isEmpty()) continue
            val bytes = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull() ?: continue
            out[line.substring(0, space)] = bytes
        }
        return out
    }

    /** The phone's RF card MBNs: card id → path, the version in use where a card has several. Blocking; root. */
    fun list(): Map<String, String> {
        val result = RootShell.run(listScript(CARD_DIR, "rf_config_*_0_0*.mbn", "-name 'rf_config_*_0_0*.mbn'"), 30_000)
        val cards = parseListing(result.out)
        if (cards.isEmpty()) throw StudioError(StudioError.Kind.NO_CARD_FILES)
        val several = cards.values.filter { it.size > 1 }.flatten()
        val read = if (several.isEmpty()) emptyMap() else read(several)
        return cards.mapValues { (_, paths) -> if (paths.size == 1) paths[0] else pickVersion(paths.associateWith { read.getValue(it) }) }
    }

    /**
     * Where SM8650 (OnePlus 12) keeps its RF cards, below /vendor/firmware_mnt: ELF objects `<hwid>_<x>_<y>.mbn` ([RfCardLegacy]) that the modem
     * fetches over TFTP as `/readonly/firmware/image/modem_pr/so/%lu_%lx_%lx.mbn`.
     */
    const val LEGACY_DIR = "image/modem_pr/so"

    /** Legacy card id ("511_0_0") → path from a listing, one path a line; only files in a folder named so. */
    fun parseLegacyListing(text: String): Map<String, String> {
        val out = sortedMapOf<String, String>()
        for (line in text.lineSequence()) {
            val path = line.trim()
            if (path.substringBeforeLast('/', "").substringAfterLast('/') != "so") continue
            val card = RfCardLegacy.cardOf(path) ?: continue
            out.putIfAbsent(card, path)
        }
        return out
    }

    /** The phone's legacy RF cards (SM8650): card id → path; empty when it has none. Blocking; root. */
    fun listLegacy(): Map<String, String> {
        return parseLegacyListing(RootShell.run(listScript(LEGACY_DIR, "*.mbn", "-path '*/modem_pr/so/*.mbn'"), 30_000).out)
    }

    /** Reads the MBNs at [paths] (from [list] or [listLegacy]): path → bytes. Blocking; root. */
    fun read(paths: Collection<String>): Map<String, ByteArray> {
        if (paths.isEmpty()) return emptyMap()
        paths.forEach { require((cardOf(it) != null || RfCardLegacy.cardOf(it) != null) && '\'' !in it) { "not an RF card path: $it" } }
        val script = paths.joinToString("\n") { "echo \"$it \$(base64 -w0 '$it')\"" }
        val result = RootShell.run(script, 120_000)
        val read = parseDump(result.out)
        val missing = paths.filter { it !in read }
        if (missing.isNotEmpty()) throw StudioError(StudioError.Kind.NO_CARD_FILES, missing.joinToString(", ") { it.substringAfterLast('/') })
        return read
    }
}
