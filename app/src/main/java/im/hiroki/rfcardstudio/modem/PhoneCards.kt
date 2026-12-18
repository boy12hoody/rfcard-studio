package im.hiroki.rfcardstudio.modem

import im.hiroki.rfcardstudio.rfcard.RfCardPhone

/** The phone's RF card MBNs, read as root ([RfCardPhone] says where they are and which of a card's versions counts). */
internal object PhoneCards {

    /** The phone's RF card MBNs: card id → path, the version in use where a card has several. Blocking; root. */
    fun list(): Map<String, String> {
        val result = RootShell.run(RfCardPhone.cardListScript(), 30_000)
        val cards = RfCardPhone.parseListing(result.out)
        if (cards.isEmpty()) throw StudioError(StudioError.Kind.NO_CARD_FILES)
        val several = cards.values.filter { it.size > 1 }.flatten()
        val read = if (several.isEmpty()) emptyMap() else read(several)
        return cards.mapValues { (_, paths) -> if (paths.size == 1) paths[0] else RfCardPhone.pickVersion(paths.associateWith { read.getValue(it) }) }
    }

    /** The phone's legacy RF cards (SM8650): card id → path; empty when it has none. Blocking; root. */
    fun listLegacy(): Map<String, String> =
        RfCardPhone.parseLegacyListing(RootShell.run(RfCardPhone.legacyListScript(), 30_000).out)

    /** Reads the MBNs at [paths] (from [list] or [listLegacy]): path → bytes. Blocking; root. */
    fun read(paths: Collection<String>): Map<String, ByteArray> {
        if (paths.isEmpty()) return emptyMap()
        val result = RootShell.run(RfCardPhone.readScript(paths), 120_000)
        val read = RfCardPhone.parseDump(result.out)
        val missing = paths.filter { it !in read }
        if (missing.isNotEmpty()) throw StudioError(StudioError.Kind.NO_CARD_FILES, missing.joinToString(", ") { it.substringAfterLast('/') })
        return read
    }
}
