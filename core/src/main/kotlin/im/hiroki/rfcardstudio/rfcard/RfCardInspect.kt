package im.hiroki.rfcardstudio.rfcard

/** What is in the modem's file system for a card, told by comparing it with the card's own files. */
object RfCardInspect {

    /** How many LTE CA, EN-DC and NR-CA (SA) combos a res holds. */
    data class Counts(val lte: Int, val endc: Int, val nrca: Int = 0)

    /** One component of a combo: "41C" is LTE band 41 with two carriers, "n78A" NR band 78 with one. */
    data class Carrier(val nr: Boolean, val band: Int, val bandClass: Char) {
        /** Carriers the class stands for: A one, B and C two, D three, E four. */
        val carriers: Int get() = when (bandClass) { 'A' -> 1; 'B', 'C' -> 2; 'D' -> 3; else -> 4 }
        val bandName: String get() = if (nr) "n$band" else "B$band"
        val label: String get() = (if (nr) "n" else "") + band + bandClass
    }

    /** A combo by name ("7A-3A+n78A") with how many variants of it (antennas, uplink) the res holds. */
    data class Combo(val name: String, val carriers: List<Carrier>, val variants: Int)

    /** What a res holds. */
    class Contents(val lte: List<Combo>, val endc: List<Combo>, val nrca: List<Combo> = emptyList()) {
        val counts: Counts get() = Counts(lte.sumOf { it.variants }, endc.sumOf { it.variants }, nrca.sumOf { it.variants })
    }

    private val CARRIER = Regex("""(n?)(\d+)([A-Z])""")

    internal fun carriers(name: String): List<Carrier> = name.split('-', '+').map { part ->
        val (nr, band, bandClass) = requireNotNull(CARRIER.matchEntire(part)) { "not a combo: $name" }.destructured
        Carrier(nr.isNotEmpty(), band.toInt(), bandClass[0])
    }

    private fun grouped(names: List<String>): List<Combo> =
        names.groupingBy { it }.eachCount().map { (name, count) -> Combo(name, carriers(name), count) }

    /** The combos of a res in the EFS layout. Throws on anything else. */
    fun contents(efsRes: ByteArray): Contents {
        val raw = raw(efsRes)
        return Contents(
            grouped(rrcRecords(raw).map { simpleLte(lteExpression(it.bytes)) }), grouped(RfCardEndc.recordNames(raw)),
            grouped(RfCardNrca.recordNames(raw).filter { name -> '_' !in name }),
        )
    }

    sealed interface InPlace {
        /** No override: the modem reads its own file. */
        data object None : InPlace

        /** One file of the pair alone; the modem ignores it. */
        data object Half : InPlace

        /** The card's own pair: an override that changes nothing. */
        data object Stock : InPlace

        class Modified(val contents: Contents) : InPlace

        /** A pair this app cannot read: the modem may come up without signal from it. */
        data object Unreadable : InPlace
    }

    /** Decompresses a res in the EFS layout (`07 <raw_size:u32> <zlib>`). */
    private fun raw(efsRes: ByteArray): ByteArray {
        require(efsRes.size > 5 && efsRes[0].toInt() == 7) { "not a res in the EFS layout" }
        val raw = RfCardZlib.decompress(efsRes, 5)
        require(raw.size.toLong() == u32le(efsRes, 1)) { "size field does not match the decompressed data" }
        return raw
    }

    fun inPlace(res: ByteArray?, cmn: ByteArray?, stockRes: ByteArray, stockCmn: ByteArray): InPlace = when {
        res == null && cmn == null -> InPlace.None
        res == null || cmn == null -> InPlace.Half
        !cmn.contentEquals(stockCmn) -> InPlace.Unreadable
        res.contentEquals(stockRes) -> InPlace.Stock
        else -> runCatching { InPlace.Modified(contents(res)) }.getOrDefault(InPlace.Unreadable)
    }
}

/**
 * Why a sub-variant was left out, as a kind the view can say in the reader's language. The generator's own reasons are
 * the Python tool's words, which the tests compare; [of] sorts them.
 */
enum class LeftOut(private val pattern: Regex) {
    NO_PATH(Regex("""^(B|n)\d+ sig_path \d+ has no base counterpart$""")),
    NEVER_PAIRED(Regex("""^(.*: )?\d+ (mid/high-band )?sig_path pairs the base card never routes together$""")),
    SHARED(Regex("""^every choice repeats a sig_path(,| or) an LNA input( or a receiver)? between two bands$|repeat a sig_path$|hold one receiver$|share a receive chain$|share an LNA input$|set an antenna switch two ways$|share a PLL but not its receivers$|share a PLL while another is free$|contiguous carriers share receivers$|transmit on one device$|holds a receiver the base card does not have$""")),
    PATH_SET(Regex("""are not a set the base card uses$|resource has \d+ receive paths for \d+ layers$""")),
    NO_ROUTE(Regex("""^(no_match|multiple|ul_ca_unclear|unsupported_mimo|unsupported_class) |^(no|\d+) donor rows match$|^no donor route row serves it$""")),
    NOT_BUILT(Regex("""^NR DL class .* is not built$|^a band group has no DL|SUL RX/TX bitmap$|contiguous carriers have no resource list$|has no contiguous resource list$""")),
    THERE_ALREADY(Regex("""already (has it|there)$""")),
    OTHER(Regex("")),
    ;

    companion object {
        fun of(reason: String): LeftOut = entries.first { it.pattern.containsMatchIn(reason) }
    }
}
