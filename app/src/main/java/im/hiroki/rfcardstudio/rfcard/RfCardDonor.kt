package im.hiroki.rfcardstudio.rfcard

/**
 * Picks the donor card for [RfCardGenerator] among the phone's other RF cards. Only cards that give a build (at least
 * one target sub-variant matched and routable on the phone's card) qualify. A donor's routes are laid out for the donor's own RF front
 * end, so among those the one whose RFFE device list is closest to what the phone's modem found comes first
 * ([RfCardRffe]); fewer appended descriptors and mappings only break ties.
 *
 * Ranking an accepted candidate: most RFFE devices matching the phone's exactly, then fewest device ids the phone
 * has and the card lacks, then most sub-variants built, then fewest descriptors appended, fewest mappings appended,
 * lowest card id. On the
 * OnePlus 13 (card 0542, 43 cards) that is 0552: 19 of its 21 devices match, against 18 for 0550/0551.
 * Without a readable scan the RFFE steps are left out and [Choice.scanProblem] says why.
 *
 * [Choice.merged] takes every accepted card at once: the one that builds most sub-variants first, the others only
 * for what is still missing ([RfCardGenerator.generate]). The RFFE match does not lead there: every route is
 * translated to the phone card's own resources, and the order only decides which donor's version of a shared
 * sub-variant is kept. On the OnePlus 13 that starts with 0850, the donor whose build ran on the phone, so the merged
 * build holds all of that one unchanged.
 */
object RfCardDonor {

    /** One candidate tried as donor; [rffe] null when it was not compared (no scan, or its cmn did not parse). */
    class Candidate(val card: String, val result: RfCardGenerator.Result, val rffe: RfCardRffe.Match?, val rffeProblem: String?)

    class Choice(
        /** The donor picked; null when no candidate gives an accepted build. */
        val best: Candidate?,
        /** Every candidate, accepted ones first in the order they rank, then the rejected ones by card. */
        val ranked: List<Candidate>,
        /** Why the RFFE match was left out of the ranking; null when the scan was read. */
        val scanProblem: String?,
        /** The build from all accepted donors together ([MERGED]); null when fewer than two were accepted. */
        val merged: Candidate? = null,
    )

    /** The [Candidate.card] of [Choice.merged]. */
    const val MERGED = "merged"

    /**
     * Builds [base] with each candidate (card id → MBN bytes, the base's own card left out) and ranks the accepted
     * ones as the class says. [scan] is `/rfc/rffe_scan/rffe_scan.dat`, or null when it could not be read
     * ([scanError] then says why).
     */
    fun choose(
        baseCard: String,
        base: ByteArray,
        candidates: Map<String, ByteArray>,
        targets: List<String>,
        scan: ByteArray? = null,
        scanError: String? = null,
        ulCa: Boolean = false,
        lowerMimo: Boolean = false,
        endc: Boolean = false,
    ): Choice {
        var scanProblem: String? = null
        val phone = if (scan == null) {
            scanProblem = scanError ?: "the RFFE scan was not read"
            null
        } else {
            try {
                RfCardRffe.parseScan(scan)
            } catch (error: IllegalArgumentException) {
                scanProblem = error.message ?: "the RFFE scan could not be read"
                null
            }
        }
        val tried = candidates.filterKeys { it != baseCard }.toSortedMap().map { (card, mbn) ->
            val result = RfCardGenerator.generate(base, mbn, targets, ulCa, lowerMimo, endc)
            var problem: String? = null
            val rffe = phone?.let {
                try {
                    RfCardRffe.match(card, mbn, it)
                } catch (error: Exception) {
                    problem = error.message ?: error.javaClass.simpleName
                    null
                }
            }
            Candidate(card, result, rffe, problem)
        }
        // A candidate whose cmn did not parse ranks after every one that was compared.
        val accepted = tried.filter { it.result.accepted }.sortedWith(
            compareBy<Candidate>(
                { -(it.rffe?.exactDeviceMatches ?: -1) },
                { it.rffe?.missingIds ?: Int.MAX_VALUE },
                { -it.result.summary!!.targetRecords },
                { it.result.summary!!.descriptorsAppended },
                { it.result.summary!!.mappingsAppended },
                { it.card },
            ),
        )
        // sortedByDescending is stable: cards that build as many stay in the order they rank.
        val order = accepted.sortedByDescending { it.result.summary!!.targetRecords }
        val merged = if (order.size < 2) null else {
            val result = RfCardGenerator.generate(base, order.map { it.card to candidates.getValue(it.card) }, targets, ulCa, lowerMimo, endc)
            if (result.accepted) Candidate(MERGED, result, null, null) else null
        }
        return Choice(accepted.firstOrNull(), accepted + tried.filter { !it.result.accepted }, scanProblem, merged)
    }
}
