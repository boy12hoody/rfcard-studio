package im.hiroki.rfcardstudio.rfcard

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Checks the generator on a whole firmware's RF cards: each card in turn as the phone's own, every other card as a
 * donor alone, and all accepted donors merged in the order [RfCardDonor] ranks them, with the view's defaults (the
 * twelve targets, UL CA, Lower MIMO, EN-DC) and no RFFE scan. Run by tools/verify-cards.sh, or by hand:
 *
 *     RFCARD_VERIFY=<folder with rf_config_XXXX_0_0.mbn> ./gradlew :app:testDebugUnitTest --tests '*CardSetVerifyTest*'
 *
 * RFCARD_VERIFY_BASES limits the bases (comma separated card ids); RFCARD_VERIFY_OUT names the report folder (default
 * app/build/cardset-verify). Skipped when RFCARD_VERIFY is not set.
 *
 * A build fails the check when it throws, when it is rejected for any reason but "nothing to build" (the donor has
 * nothing the base can take), when a donor's EN-DC step was left out for any reason but a card without an EN-DC table
 * ([assertNoFailedEndc]), or when the merged build is rejected or holds fewer LTE or EN-DC combos than the best single
 * donor's. Every build goes to report.tsv with its EFS SHA-256, so tools/verify/python_parity.py can rebuild a sample
 * with res_twca_routes.py and compare.
 */
class CardSetVerifyTest {

    /**
     * One build, kept small: 3,660 builds of big cards do not fit in memory with their bytes, so only the summary
     * and the EFS file's hash stay ([result] has a placeholder for the bytes, enough for [RfCardDonor.rank]).
     */
    private class Row(
        val base: String,
        val donor: String,
        val status: String,
        val rank: Int,
        val result: RfCardGenerator.Result?,
        val note: String,
        val sha: String = "",
    ) {
        fun tsv(): String {
            val s = result?.summary
            return listOf(
                base, donor, status, if (rank > 0) rank.toString() else "",
                s?.lteBefore ?: "", s?.lteAfter ?: "", s?.endc?.endcBefore ?: "", s?.endc?.endcAfter ?: "",
                sha, note.replace('\t', ' ').replace('\n', ' '),
            ).joinToString("\t")
        }
    }

    private fun row(base: String, donor: String, status: String, result: RfCardGenerator.Result?, note: String): Row {
        val small = result?.let {
            RfCardGenerator.Result(it.targets, emptyList(), emptyList(), it.rejections, it.summary, null, if (it.accepted) ByteArray(0) else null, null)
        }
        return Row(base, donor, status, 0, small, note, result?.efsRes?.let(::sha256Hex).orEmpty())
    }

    private fun endcProblem(result: RfCardGenerator.Result): String? =
        result.summary?.endc?.skippedDonors.orEmpty()
            .filterValues { it != RfCardEndc.NO_ENDC && it != RfCardEndc.NO_DONOR_ENDC }
            .takeIf { it.isNotEmpty() }?.let { "EN-DC step failed: $it" }

    private fun generate(base: ByteArray, donors: List<Pair<String, ByteArray>>): RfCardGenerator.Result =
        RfCardGenerator.generate(
            base, donors, RfCardGenerator.DEFAULT_TARGETS,
            RfCardGenerator.DEFAULT_UL_CA, RfCardGenerator.DEFAULT_LOWER_MIMO, RfCardGenerator.DEFAULT_ENDC,
        )

    @Test
    fun everyCardAsTheBase() {
        val root = System.getenv("RFCARD_VERIFY").orEmpty().trim()
        assumeTrue("RFCARD_VERIFY is not set; the card set check skips", root.isNotEmpty())
        val files = File(root).walkTopDown().filter { it.isFile && it.name.startsWith("rf_config_") && it.name.endsWith(".mbn") }.toList()
        // A card in several versions (SM8975) is the one the app takes on a phone (RfCardPhone.pick).
        val byPath = files.filter { RfCardPhone.cardOf(it.name) != null }.associate { it.path to it.readBytes() }
        val picked = RfCardPhone.pick(byPath)
        val cards = picked.mapValues { byPath.getValue(it.value) }.toSortedMap()
        val versions = picked.values.map { File(it).name }.filter { RfCardPhone.versionOf(it).orEmpty().isNotEmpty() }
        val unpicked = byPath.keys.map { File(it).name }.filter { RfCardPhone.versionOf(it).orEmpty().isNotEmpty() && it !in versions }.sorted()
        val unread = files.filter { RfCardPhone.cardOf(it.name) == null }.map { it.name }.sorted()
        assertTrue(
            "no rf_config_XXXX_0_0.mbn under $root" + if (unread.isNotEmpty()) "; card files the app does not take: $unread" else "",
            cards.isNotEmpty(),
        )
        val bases = System.getenv("RFCARD_VERIFY_BASES").orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
            .ifEmpty { cards.keys.toList() }
        val missing = bases.filter { it !in cards }
        assertTrue("no card file for base(s) $missing", missing.isEmpty())
        val out = File(System.getenv("RFCARD_VERIFY_OUT").orEmpty().ifEmpty { "build/cardset-verify" }).apply { mkdirs() }

        val started = System.nanoTime()
        val pool = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors())
        try {
            // Every single build at once: the big cards dominate, so per-pair tasks keep every core busy.
            val singles: Map<Pair<String, String>, Future<Row>> = bases.flatMap { base ->
                cards.keys.filter { it != base }.map { donor ->
                    (base to donor) to pool.submit(Callable {
                        try {
                            val result = generate(cards.getValue(base), listOf(donor to cards.getValue(donor)))
                            when {
                                result.accepted -> endcProblem(result)?.let { row(base, donor, "FAIL", result, it) }
                                    ?: row(base, donor, "accepted", result, "")
                                result.rejections.firstOrNull() == "nothing to build" -> row(base, donor, "nothing", null, "")
                                else -> row(base, donor, "FAIL", result, result.rejections.joinToString("; "))
                            }
                        } catch (error: Exception) {
                            Row(base, donor, "FAIL", 0, null, "${error.javaClass.simpleName}: ${error.message}")
                        }
                    })
                }
            }.toMap()

            val merges = bases.map { base ->
                pool.submit(Callable {
                    val rows = cards.keys.filter { it != base }.map { singles.getValue(base to it).get() }
                    val accepted = rows.filter { it.status == "accepted" }
                    val ranked = RfCardDonor.rank(accepted.map { RfCardDonor.Candidate(it.donor, it.result!!, null, null) })
                    val rankOf = ranked.withIndex().associate { (i, c) -> c.card to i + 1 }
                    val all = rows.map { r -> rankOf[r.donor]?.let { Row(r.base, r.donor, r.status, it, r.result, r.note, r.sha) } ?: r }.toMutableList()
                    if (ranked.size >= 2) {
                        val best = ranked.first().result.summary!!
                        all += try {
                            val result = generate(cards.getValue(base), ranked.map { it.card to cards.getValue(it.card) })
                            val s = result.summary
                            val note = when {
                                !result.accepted -> result.rejections.joinToString("; ")
                                endcProblem(result) != null -> endcProblem(result)!!
                                s!!.lteAfter < best.lteAfter -> "merged LTE ${s.lteAfter} < best single ${best.lteAfter}"
                                (s.endc?.endcAfter ?: 0) < (best.endc?.endcAfter ?: 0) -> "merged EN-DC ${s.endc?.endcAfter} < best single ${best.endc?.endcAfter}"
                                else -> ""
                            }
                            row(base, RfCardDonor.MERGED, if (note.isEmpty()) "accepted" else "FAIL", result,
                                note.ifEmpty { "order " + ranked.joinToString(",") { it.card } })
                        } catch (error: Exception) {
                            Row(base, RfCardDonor.MERGED, "FAIL", 0, null, "${error.javaClass.simpleName}: ${error.message}")
                        }
                    }
                    all
                })
            }
            val rows = merges.flatMap { it.get() }
            val seconds = (System.nanoTime() - started) / 1e9

            File(out, "report.tsv").writeText(
                (listOf("base\tdonor\tstatus\trank\tlte_before\tlte_after\tendc_before\tendc_after\tefs_sha256\tnote") + rows.map { it.tsv() })
                    .joinToString("\n") + "\n",
            )
            val lines = bases.map { base ->
                val mine = rows.filter { it.base == base }
                val accepted = mine.filter { it.status == "accepted" && it.donor != RfCardDonor.MERGED }
                val top = mine.firstOrNull { it.donor == RfCardDonor.MERGED && it.status == "accepted" } ?: mine.firstOrNull { it.rank == 1 }
                val s = top?.result?.summary
                val after = if (s == null) "nothing to add" else
                    "LTE ${s.lteBefore}→${s.lteAfter}  EN-DC ${s.endc?.endcBefore}→${s.endc?.endcAfter}" + if (top.donor == RfCardDonor.MERGED) "" else " (one donor)"
                "%-6s donors %2d/%2d  best %-6s %s  failures %d".format(
                    base, accepted.size, cards.size - 1, mine.firstOrNull { it.rank == 1 }?.donor ?: "-", after, mine.count { it.status == "FAIL" },
                )
            }
            val failures = rows.filter { it.status == "FAIL" }
            val summary = buildString {
                appendLine("$root: ${cards.size} cards, ${bases.size} bases, ${rows.size} builds, ${failures.size} failures, %.1f s".format(seconds))
                if (unread.isNotEmpty()) appendLine("card files the app does not take: $unread")
                if (unpicked.isNotEmpty()) appendLine("versions left for another of the same card: $unpicked")
                lines.forEach(::appendLine)
                failures.take(50).forEach { appendLine("FAIL base ${it.base} donor ${it.donor}: ${it.note}") }
            }
            File(out, "summary.txt").writeText(summary)
            println(summary)
            assertTrue("${failures.size} failing build(s), see ${File(out, "summary.txt").absolutePath}", failures.isEmpty())
        } finally {
            pool.shutdownNow()
        }
    }
}
