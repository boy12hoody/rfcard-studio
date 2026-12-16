package im.hiroki.rfcardstudio.rfcard

import im.hiroki.rfcardstudio.modem.RootShell
import im.hiroki.rfcardstudio.modem.StudioError
import java.util.Base64

/**
 * The phone's RF card MBNs, read as root. On the OnePlus 13 (SM8750) the 43 cards are
 * `rf_config_XXXX_0_0.mbn` under [CARD_DIR] in the mounted modem partition (qcom-rfcard-efs-override
 * docs/findings.md §1); other phones may keep them elsewhere, so a miss there searches /vendor/firmware_mnt.
 */
object RfCardPhone {

    /** Where the OnePlus 13 keeps its RF cards (findings.md §1: `modem_pr/mcfg/configs/mcfg_ddr/rf/` in modem.img). */
    const val CARD_DIR = "/vendor/firmware_mnt/image/modem_pr/mcfg/configs/mcfg_ddr/rf"

    /** The mounted modem partition, searched when [CARD_DIR] has no card. */
    const val FIRMWARE_ROOT = "/vendor/firmware_mnt"

    /** `rf_config_XXXX_0_0.mbn` → "XXXX" (res_twca_routes.py base_card_id: `name[10:14]`). */
    private val CARD_FILE = Regex("""(?:^|/)rf_config_(\d{4})_0_0\.mbn$""")

    /** The modem writes it when it scans its RF buses at start; its header names the card in use. */
    const val SCAN_PATH = "/rfc/rffe_scan/rffe_scan.dat"

    /** The card id an MBN file name carries, or null when it is not an RF card MBN. */
    fun cardOf(path: String): String? = CARD_FILE.find(path.trim())?.groupValues?.get(1)

    /** The card number of rffe_scan.dat ([RfCardRffe.Scan.card]: 542) as the MBN names it: "0542". */
    fun cardId(card: Long): String = "%04d".format(card)

    /** The EFS files the modem reads instead of the MBN's (findings.md §2): both must be there. */
    fun resPath(card: String) = "/rfc/${card}_0_res.dat"
    fun cmnPath(card: String) = "/rfc/${card}_0_cmn.dat"

    /** Card id → MBN path from a listing (one path a line); the first path of a card wins. */
    fun parseListing(text: String): Map<String, String> {
        val cards = sortedMapOf<String, String>()
        for (line in text.lineSequence()) {
            val path = line.trim()
            val card = cardOf(path) ?: continue
            cards.putIfAbsent(card, path)
        }
        return cards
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

    /** The phone's RF card MBNs: card id → path. Blocking; root. */
    fun list(): Map<String, String> {
        val script = "ls $CARD_DIR/rf_config_*_0_0.mbn 2>/dev/null || find $FIRMWARE_ROOT -name 'rf_config_*_0_0.mbn' 2>/dev/null"
        val result = RootShell.run(script, 30_000)
        val cards = parseListing(result.out)
        if (cards.isEmpty()) throw StudioError(StudioError.Kind.NO_CARD_FILES)
        return cards
    }

    /** Reads the MBNs at [paths] (from [list]): path → bytes. Blocking; root. */
    fun read(paths: Collection<String>): Map<String, ByteArray> {
        if (paths.isEmpty()) return emptyMap()
        paths.forEach { require(cardOf(it) != null && '\'' !in it) { "not an RF card path: $it" } }
        val script = paths.joinToString("\n") { "echo \"$it \$(base64 -w0 '$it')\"" }
        val result = RootShell.run(script, 120_000)
        val read = parseDump(result.out)
        val missing = paths.filter { it !in read }
        if (missing.isNotEmpty()) throw StudioError(StudioError.Kind.NO_CARD_FILES, missing.joinToString(", ") { it.substringAfterLast('/') })
        return read
    }
}
