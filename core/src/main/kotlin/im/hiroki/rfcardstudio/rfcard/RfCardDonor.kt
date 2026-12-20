package im.hiroki.rfcardstudio.rfcard

import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/**
 * Picks the donor card for [RfCardGenerator] among the phone's other RF cards. Only cards that give a build (at least
 * one target sub-variant matched and routable on the phone's card) qualify.
 *
 * Ranking an accepted candidate: most sub-variants built, then most RFFE devices matching the phone's exactly
 * ([RfCardRffe]), fewest device ids the phone has and the card lacks, fewest descriptors appended, fewest mappings
 * appended, lowest card id. What a card adds leads because every route is translated to the phone card's own
 * resources and checked against its cmn, whatever front end the donor was laid out for; the RFFE match only orders
 * cards that add as much. Ranked the other way round, the closest front end won even when it added next to nothing:
 * on the OnePlus 15 (card 0305, 61 cards, 2026-12-16; 0305's own cmn standing in for the scan) card 0307 matches 17
 * of 0305's 21 devices but builds one sub-variant, against 51 for 0857 (10 of 21). On the OnePlus 13 (card 0542, 43 cards) 0850 comes first (40
 * sub-variants with the view's defaults; its build ran on the phone, 2026-12-16), before 0552 (19 of 21 devices).
 * Without a readable scan the RFFE steps are left out and [Choice.scanProblem] says why.
 *
 * [Choice.merged] takes every accepted card at once in that order: the first one whole, the others only for what is
 * still missing ([RfCardGenerator.generate]), so the merged build starts with [Choice.best]. On the OnePlus 13 that
 * is 0850, so the merged build holds all of its build unchanged.
 *
 * Cards from elsewhere ([choose]'s fiveGOnly, such as another phone's firmware) go into the merged build only, after
 * the phone's own cards, by card id, and give EN-DC and NR-CA combos only ([RfCardGenerator.generate]): the LTE build
 * stays the one from the phone's own cards. The single builds never take them.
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
        /**
     * The build from all accepted donors together ([MERGED]), with the fiveGOnly cards; null when fewer than two were
     * accepted and there are no fiveGOnly cards.
     */
        val merged: Candidate? = null,
    )

    /** The [Candidate.card] of [Choice.merged]. */
    const val MERGED = "merged"

    /**
     * Accepted candidates in the order [choose] ranks and merges them (see the class). A candidate whose cmn did not
     * parse ranks after every one that was compared and adds as much.
     */
    internal fun rank(accepted: List<Candidate>): List<Candidate> = accepted.sortedWith(
        compareBy<Candidate>(
            { -it.result.summary!!.targetRecords },
            { -(it.rffe?.exactDeviceMatches ?: -1) },
            { it.rffe?.missingIds ?: Int.MAX_VALUE },
            { it.result.summary!!.descriptorsAppended },
            { it.result.summary!!.mappingsAppended },
            { it.card },
        ),
    )

    /**
     * Builds [base] with each candidate (card id → MBN bytes, the base's own card left out) and ranks the accepted
     * ones as the class says. [scan] is `/rfc/rffe_scan/rffe_scan.dat`, or null when it could not be read
     * ([scanError] then says why). [fiveGOnly] (card id → MBN, or a RES out of a [FiveGPack]) only add EN-DC and NR-CA combos to the merged build,
     * and with [fiveGNewBandsOnly] only those of bands the build has none of, besides the band sets in [fiveGWholeBands], or all but those in [fiveGHeldBands] ([RfCardGenerator.generate]).
     */
    fun choose(
        baseCard: String,
        base: ByteArray,
        candidates: Map<String, ByteArray>,
        targets: List<String>?,
        scan: ByteArray? = null,
        scanError: String? = null,
        ulCa: Boolean = false,
        lowerMimo: Boolean = false,
        endc: Boolean = false,
        nrca: Boolean = false,
        fiveGOnly: Map<String, ByteArray> = emptyMap(),
        fiveGNewBandsOnly: Boolean = false,
        fiveGWholeBands: Set<Set<Pair<Int, Int>>> = emptySet(),
        fiveGHeldBands: Set<Set<Pair<Int, Int>>>? = null,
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
        // Each candidate is built on its own, so they are built side by side, one per core; the order stays the cards'.
        val cache = RfCardGenerator.DonorCache()
        val pool = Executors.newFixedThreadPool(buildThreads())
        val tried = try {
            candidates.filterKeys { it != baseCard }.toSortedMap().map { (card, mbn) ->
                pool.submit(Callable {
                    val result = RfCardGenerator.generate(base, listOf(card to mbn), targets, ulCa, lowerMimo, endc, cache, nrca)
                    cache.settle(card, result.accepted)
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
                })
            }.map { future ->
                try {
                    future.get()
                } catch (error: ExecutionException) {
                    throw error.cause ?: error
                }
            }
        } finally {
            pool.shutdownNow()
        }
        val accepted = rank(tried.filter { it.result.accepted })
        val order = accepted
        val extra = fiveGOnly.toSortedMap().map { it.key to it.value }
        val merged = if (order.isEmpty() || order.size < 2 && extra.isEmpty()) null else {
            val result = RfCardGenerator.generate(
                base, order.map { it.card to candidates.getValue(it.card) }, targets, ulCa, lowerMimo, endc, cache, nrca, extra, fiveGNewBandsOnly, fiveGWholeBands, fiveGHeldBands,
            )
            if (result.accepted) Candidate(MERGED, result, null, null) else null
        }
        return Choice(accepted.firstOrNull(), accepted + tried.filter { !it.result.accepted }, scanProblem, merged)
    }

    /** A build can hold some 100 MB while it searches (the tests run with 4 GB). */
    private const val HEAP_PER_BUILD = 96L shl 20

    /**
     * How many candidates are built side by side: one per core, eight at most, and no more than the heap has room
     * for. An Android app has 256 MB (512 MB with largeHeap), where eight at once ran out of memory in "Find combos"
     * (2026-12-20, OutOfMemoryError in the EN-DC search).
     */
    internal fun buildThreads(maxHeap: Long = Runtime.getRuntime().maxMemory(), cores: Int = Runtime.getRuntime().availableProcessors()): Int =
        minOf(cores.toLong(), 8L, maxHeap / HEAP_PER_BUILD).toInt().coerceAtLeast(1)
}
