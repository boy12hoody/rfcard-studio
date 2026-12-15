package com.efira.app.modem.qc.rfcard

/**
 * Picks the donor card for [RfCardGenerator]: among the phone's other RF cards, the one with which every target
 * sub-variant matches exactly one route row and the fewest descriptors have to be appended. That is why the
 * Python tool's run on the OnePlus 13 used 0550 (qcom-rfcard-efs-override docs/findings.md §3: the new routes are
 * the donor's routes, so the fewer of them the base has to take, the closer the result stays to its own card).
 */
object RfCardDonor {

    /** One candidate tried as donor. */
    class Candidate(val card: String, val result: RfCardGenerator.Result)

    class Choice(
        /** The donor picked; null when no candidate gives an accepted build. */
        val best: Candidate?,
        /** Every candidate, accepted ones first in the order they rank, then the rejected ones by card. */
        val ranked: List<Candidate>,
    )

    /**
     * Builds [base] with each candidate (card id → MBN bytes, the base's own card left out) and ranks the accepted
     * ones: fewest descriptors appended, then fewest mappings appended, then the lowest card id, so equal donors
     * give the same answer every time (0550 and 0551 tie on the OnePlus 13 and give the same RES).
     */
    fun choose(baseCard: String, base: ByteArray, candidates: Map<String, ByteArray>, targets: List<String>): Choice {
        val tried = candidates.filterKeys { it != baseCard }.toSortedMap()
            .map { (card, mbn) -> Candidate(card, RfCardGenerator.generate(base, mbn, targets)) }
        val accepted = tried.filter { it.result.accepted }.sortedWith(
            compareBy<Candidate>(
                { it.result.summary!!.descriptorsAppended },
                { it.result.summary!!.mappingsAppended },
                { it.card },
            ),
        )
        return Choice(accepted.firstOrNull(), accepted + tried.filter { !it.result.accepted })
    }
}
