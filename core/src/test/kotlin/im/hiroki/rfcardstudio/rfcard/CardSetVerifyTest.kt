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
 * donor alone, and all accepted donors merged in the order [RfCardDonor] ranks them, with the view's defaults (every
 * combo the donors have, UL CA, Lower MIMO, EN-DC and NR-CA of every band) and no RFFE scan. Run by tools/verify-cards.sh, or by hand:
 *
 *     RFCARD_VERIFY=<folder with rf_config_XXXX_0_0.mbn> ./gradlew :app:testDebugUnitTest --tests '*CardSetVerifyTest*'
 *
 * RFCARD_VERIFY_BASES limits the bases (comma separated card ids); RFCARD_VERIFY_OUT names the report folder (default
 * core/build/cardset-verify). Skipped when RFCARD_VERIFY is not set.
 *
 * RFCARD_VERIFY_MORE names a folder of cards from another firmware: each base then also gets the merged build with
 * them as EN-DC / NR-CA only cards ([RfCardGenerator.generate] fiveGOnly, by card id, ids the firmware has left out),
 * row "merged+more". It fails when its LTE records are not those of the build without them, or it holds fewer EN-DC
 * or NR-CA combos. Row "merged+new" is the same build with fiveGNewBandsOnly, the baseline of the app's test of the
 * built-in combos: it fails when a record or a band group of the build without them is gone or changed, when it
 * holds a band group more, or when a record it adds is of bands that build has a record of ([newBandsProblem]).
 * Row "merged+some" gives every other of [FiveGAddBack.groups] back whole, as the app's test of the built-in combos
 * builds; it fails when giving all of them back is not the "merged+more" build byte for byte.
 *
 * A build fails the check when it throws, when it is rejected for any reason but "nothing to build" (the donor has
 * nothing the base can take), when a donor's EN-DC or NR-CA step was left out for any reason but a card without such
 * a table ([assertNoFailedEndc], [assertNoFailedNrca]), when a row breaks the receiver rules ([receiverClashes]), when
 * an NR-CA record of the build finds no row that serves it ([nrcaProblem]), or when the merged build is rejected or
 * holds fewer LTE, EN-DC or NR-CA combos than the best single donor's. Every build goes to report.tsv with its EFS SHA-256, so tools/verify/python_parity.py can rebuild a sample
 * with res_twca_routes.py and compare.
 *
 * SM8650 firmware has no rf_config files: its cards are `modem_pr/so/<hwid>_<x>_<y>.mbn` ELF objects ([RfCardLegacy]).
 * [everyLegacyCardAsTheBase] checks those the same way (every card as base, every other as donor alone, then all
 * accepted donors merged; every combo the donor has, Lower MIMO on) and writes legacy-report.tsv with each output's
 * SHA-256, for tools/verify/legacy_parity.py. A legacy build fails when it throws, when any of its checks fails, when
 * it is rejected for anything but "nothing to build", or when the merged build holds fewer combos than the best single.
 */
/** The row of the merged build with RFCARD_VERIFY_MORE's cards. */
private const val MERGED_MORE = "merged+more"

/** The row of that build with fiveGNewBandsOnly. */
private const val MERGED_NEW = "merged+new"

/** The row of that build with every other group of [FiveGAddBack.groups] given back. */
private const val MERGED_SOME = "merged+some"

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
                s?.nrca?.nrcaBefore ?: "", s?.nrca?.nrcaAfter ?: "", sha, note.replace('\t', ' ').replace('\n', ' '),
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
            ?: result.summary?.nrca?.skippedDonors.orEmpty()
                .filterValues { it != RfCardNrca.NO_NRCA && it != RfCardNrca.NO_DONOR_NRCA }
                .takeIf { it.isNotEmpty() }?.let { "NR-CA step failed: $it" }

    /** The rows of an accepted build that break the receiver rules, as a failure note ([receiverClashes]). */
    private fun receiverProblem(baseRaw: ByteArray, baseCmn: ByteArray, phoneCards: Set<Int>, result: RfCardGenerator.Result): String? =
        // A stock card's own quirks (a contiguous class D component without a 5.66 on SM8975) do not count; rows move
        // when others are inserted, so they are told apart by table and content, not by row index.
        receiverClashes(baseRaw, result.raw!!, baseCmn, phoneCards).let { built ->
            fun key(line: String) = line.substringBefore('/') + line.substringAfter(':')
            val stock = receiverClashes(baseRaw, baseRaw, baseCmn, phoneCards).map(::key).toSet()
            built.filter { key(it) !in stock }
        }
            .takeIf { it.isNotEmpty() }
            ?.let { "${it.size} rows break the receiver rules: ${it.take(3).joinToString("; ")}" }
            ?: nrcaProblem(baseRaw, result.raw!!)

    private fun generate(
        base: ByteArray,
        donors: List<Pair<String, ByteArray>>,
        fiveGOnly: List<Pair<String, ByteArray>> = emptyList(),
        fiveGNewBandsOnly: Boolean = false,
        fiveGWholeBands: Collection<String> = emptyList(),
    ): RfCardGenerator.Result =
        RfCardGenerator.generate(
            base, donors, null,
            RfCardGenerator.DEFAULT_UL_CA, RfCardGenerator.DEFAULT_LOWER_MIMO, RfCardGenerator.DEFAULT_ENDC,
            nrca = RfCardGenerator.DEFAULT_NRCA, fiveGOnly = fiveGOnly, fiveGNewBandsOnly = fiveGNewBandsOnly,
            fiveGWholeBands = FiveGAddBack.wholeBands(fiveGWholeBands),
        )

    /**
     * Why [built] is not [without] with nothing but records of bands it had no record of, made of its band groups
     * ([RfCardEndc.Own]); null when it is. EN-DC and NR-CA each.
     */
    private fun newBandsProblem(built: ByteArray, without: ByteArray): String? {
        for (nrca in listOf(false, true)) {
            val what = if (nrca) "NR-CA" else "EN-DC"
            if (!(if (nrca) RfCardNrca.hasNrca(without) else RfCardEndc.hasEndc(without))) continue
            val before = RfCardEndc.own(without, nrca)
            if (RfCardEndc.own(built, nrca).groups != before.groups) return "the band groups are not those of the build without more cards"
            val numbers = if (nrca) RfCardEndc.NRCA_RRC else RfCardEndc.ENDC_RRC
            fun records(raw: ByteArray) = RfCardEndc.Rrc(field(protobufFields(raw), 7).valueBytes, numbers).let { rrc -> rrc.refs.indices.map(rrc::record) }
            val old = records(without)
            val new = records(built)
            if (new.take(old.size) != old) return "$what records of the build without more cards are gone or changed"
            new.drop(old.size).firstOrNull { RfCardEndc.bandSet(it.first) in before.bandSets }
                ?.let { return "$what record ${RfCardEndc.recordExpression(it.first)} is of bands the build without more cards combines" }
        }
        return null
    }

    /**
     * What the cards hold besides res and cmn, so that a new phone's firmware shows what the app does not look at: the
     * folders of the small EFS files (item type 26, res_roundtrip.py unread_files) and other item types; null for none.
     */
    private fun notBuilt(cards: Collection<ByteArray>): String? {
        val held = sortedMapOf<String, Int>()
        for (mbn in cards) {
            RfCardMbn.parseSegment(RfCardMbn.mcfgSegment(mbn)).items.filter { it.type != 27 }.map { item ->
                if (item.type == 26) String(item.raw, 12, u16le(item.raw, 10)).trimEnd('\u0000').substringBeforeLast('/')
                else "item type ${item.type}"
            }.distinct().forEach { held.merge(it, 1, Int::plus) }
        }
        return held.takeIf { it.isNotEmpty() }?.let { "besides res and cmn: " + it.entries.joinToString { (what, n) -> "$what on $n cards" } }
    }

    @Test
    fun everyCardAsTheBase() {
        val root = System.getenv("RFCARD_VERIFY").orEmpty().trim()
        assumeTrue("RFCARD_VERIFY is not set; the card set check skips", root.isNotEmpty())
        val files = File(root).walkTopDown().filter { it.isFile && it.name.startsWith("rf_config_") && it.name.endsWith(".mbn") }.toList()
        // An SM8650 firmware has only legacy cards: everyLegacyCardAsTheBase checks those.
        assumeTrue(
            "no rf_config files, only modem_pr/so legacy cards",
            files.isNotEmpty() || File(root).walkTopDown().none { it.isFile && it.parentFile?.name == "so" && RfCardLegacy.cardOf(it.name) != null },
        )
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
        val moreRoot = System.getenv("RFCARD_VERIFY_MORE").orEmpty().trim()
        val more = if (moreRoot.isEmpty()) emptyList() else if (File(moreRoot).isFile) {
            FiveGPack.parse(File(moreRoot).readText()).cards().filterKeys { it !in cards }.toList()
        } else File(moreRoot).walkTopDown()
            .filter { it.isFile }
            .mapNotNull { f -> RfCardPhone.cardOf(f.name)?.takeIf { it !in cards }?.let { it to f } }
            .toList().sortedBy { it.first }.distinctBy { it.first }
            .map { (card, f) -> card to f.readBytes() }
        assertTrue("RFCARD_VERIFY_MORE: no card there the firmware lacks", moreRoot.isEmpty() || more.isNotEmpty())
        val out = File(System.getenv("RFCARD_VERIFY_OUT").orEmpty().ifEmpty { "build/cardset-verify" }).apply { mkdirs() }

        val baseRaws = bases.associateWith { readCard(cards.getValue(it)).raw }
        val phoneCards = cards.values.flatMapTo(HashSet()) { receiversOf(readCard(it).raw) }
        val baseCmns = bases.associateWith { cardCmn(readCard(cards.getValue(it))) }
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
                                result.accepted -> (endcProblem(result) ?: receiverProblem(baseRaws.getValue(base), baseCmns.getValue(base), phoneCards, result))
                                    ?.let { row(base, donor, "FAIL", result, it) }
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
                    // The build without more cards, whole: the rows keep only its summary.
                    var plain: RfCardGenerator.Result? = null
                    if (ranked.size >= 2) {
                        val best = ranked.first().result.summary!!
                        all += try {
                            val result = generate(cards.getValue(base), ranked.map { it.card to cards.getValue(it.card) })
                            plain = result
                            val s = result.summary
                            val note = when {
                                !result.accepted -> result.rejections.joinToString("; ")
                                endcProblem(result) != null -> endcProblem(result)!!
                                receiverProblem(baseRaws.getValue(base), baseCmns.getValue(base), phoneCards, result) != null -> receiverProblem(baseRaws.getValue(base), baseCmns.getValue(base), phoneCards, result)!!
                                s!!.lteAfter < best.lteAfter -> "merged LTE ${s.lteAfter} < best single ${best.lteAfter}"
                                (s.endc?.endcAfter ?: 0) < (best.endc?.endcAfter ?: 0) -> "merged EN-DC ${s.endc?.endcAfter} < best single ${best.endc?.endcAfter}"
                                (s.nrca?.nrcaAfter ?: 0) < (best.nrca?.nrcaAfter ?: 0) -> "merged NR-CA ${s.nrca?.nrcaAfter} < best single ${best.nrca?.nrcaAfter}"
                                else -> ""
                            }
                            row(base, RfCardDonor.MERGED, if (note.isEmpty()) "accepted" else "FAIL", result,
                                note.ifEmpty { "order " + ranked.joinToString(",") { it.card } })
                        } catch (error: Exception) {
                            Row(base, RfCardDonor.MERGED, "FAIL", 0, null, "${error.javaClass.simpleName}: ${error.message}")
                        }
                    }
                    if (more.isNotEmpty() && ranked.isNotEmpty()) {
                        // Without more cards, the LTE build is the merged one, or the only donor's.
                        val without = plain ?: generate(cards.getValue(base), ranked.map { it.card to cards.getValue(it.card) })
                        val order = "order " + ranked.joinToString(",") { it.card } + "; more " + more.joinToString(",") { it.first }
                        var whole: RfCardGenerator.Result? = null
                        var kept: RfCardGenerator.Result? = null
                        all += try {
                            val result = generate(cards.getValue(base), ranked.map { it.card to cards.getValue(it.card) }, more)
                            whole = result
                            val s = result.summary
                            val p = without.summary
                            val note = when {
                                !result.accepted -> result.rejections.joinToString("; ")
                                p == null || without.raw == null -> "no build without more cards to compare"
                                endcProblem(result) != null -> endcProblem(result)!!
                                receiverProblem(baseRaws.getValue(base), baseCmns.getValue(base), phoneCards, result) != null -> receiverProblem(baseRaws.getValue(base), baseCmns.getValue(base), phoneCards, result)!!
                                rrcRecords(result.raw!!) != rrcRecords(without.raw!!) -> "LTE records differ from the build without more cards"
                                (s!!.endc?.endcAfter ?: 0) < (p.endc?.endcAfter ?: 0) -> "EN-DC ${s.endc?.endcAfter} < ${p.endc?.endcAfter} without more cards"
                                (s.nrca?.nrcaAfter ?: 0) < (p.nrca?.nrcaAfter ?: 0) -> "NR-CA ${s.nrca?.nrcaAfter} < ${p.nrca?.nrcaAfter} without more cards"
                                else -> ""
                            }
                            row(base, MERGED_MORE, if (note.isEmpty()) "accepted" else "FAIL", result, note.ifEmpty { order })
                        } catch (error: Exception) {
                            Row(base, MERGED_MORE, "FAIL", 0, null, "${error.javaClass.simpleName}: ${error.message}")
                        }
                        all += try {
                            val result = generate(cards.getValue(base), ranked.map { it.card to cards.getValue(it.card) }, more, fiveGNewBandsOnly = true)
                            val note = when {
                                !result.accepted -> result.rejections.joinToString("; ")
                                without.raw == null -> "no build without more cards to compare"
                                endcProblem(result) != null -> endcProblem(result)!!
                                receiverProblem(baseRaws.getValue(base), baseCmns.getValue(base), phoneCards, result) != null -> receiverProblem(baseRaws.getValue(base), baseCmns.getValue(base), phoneCards, result)!!
                                rrcRecords(result.raw!!) != rrcRecords(without.raw!!) -> "LTE records differ from the build without more cards"
                                else -> newBandsProblem(result.raw!!, without.raw!!).orEmpty()
                            }
                            kept = result
                            row(base, MERGED_NEW, if (note.isEmpty()) "accepted" else "FAIL", result, note.ifEmpty { order })
                        } catch (error: Exception) {
                            Row(base, MERGED_NEW, "FAIL", 0, null, "${error.javaClass.simpleName}: ${error.message}")
                        }
                        val wholeRaw = whole?.takeIf { it.accepted }?.raw
                        val keptRaw = kept?.takeIf { it.accepted }?.raw
                        if (wholeRaw != null && keptRaw != null) all += try {
                            val donors = ranked.map { it.card to cards.getValue(it.card) }
                            val groups = FiveGAddBack.groups(keptRaw, wholeRaw).map { it.bands }
                            val some = groups.filterIndexed { i, _ -> i % 2 == 0 }
                            val back = generate(cards.getValue(base), donors, more, fiveGNewBandsOnly = true, fiveGWholeBands = groups)
                            val result = generate(cards.getValue(base), donors, more, fiveGNewBandsOnly = true, fiveGWholeBands = some)
                            val note = when {
                                !back.efsRes.contentEquals(whole!!.efsRes) -> "every group given back is not the build with more cards"
                                !result.accepted -> result.rejections.joinToString("; ")
                                endcProblem(result) != null -> endcProblem(result)!!
                                receiverProblem(baseRaws.getValue(base), baseCmns.getValue(base), phoneCards, result) != null -> receiverProblem(baseRaws.getValue(base), baseCmns.getValue(base), phoneCards, result)!!
                                rrcRecords(result.raw!!) != rrcRecords(wholeRaw) -> "LTE records differ from the build with more cards"
                                else -> ""
                            }
                            row(base, MERGED_SOME, if (note.isEmpty()) "accepted" else "FAIL", result,
                                note.ifEmpty { "$order; whole ${some.joinToString(",")}; ${groups.size} groups" })
                        } catch (error: Exception) {
                            Row(base, MERGED_SOME, "FAIL", 0, null, "${error.javaClass.simpleName}: ${error.message}")
                        }
                    }
                    all
                })
            }
            val rows = merges.flatMap { it.get() }
            val seconds = (System.nanoTime() - started) / 1e9

            File(out, "report.tsv").writeText(
                (listOf("base\tdonor\tstatus\trank\tlte_before\tlte_after\tendc_before\tendc_after\tnrca_before\tnrca_after\tefs_sha256\tnote") + rows.map { it.tsv() })
                    .joinToString("\n") + "\n",
            )
            val lines = bases.map { base ->
                val mine = rows.filter { it.base == base }
                val accepted = mine.filter { it.status == "accepted" && it.donor != RfCardDonor.MERGED && it.donor != MERGED_MORE && it.donor != MERGED_NEW && it.donor != MERGED_SOME }
                val top = mine.firstOrNull { it.donor == RfCardDonor.MERGED && it.status == "accepted" } ?: mine.firstOrNull { it.rank == 1 }
                val s = top?.result?.summary
                val after = if (s == null) "nothing to add" else
                    "LTE ${s.lteBefore}→${s.lteAfter}  EN-DC ${s.endc?.endcBefore}→${s.endc?.endcAfter}  NR-CA ${s.nrca?.nrcaBefore}→${s.nrca?.nrcaAfter}" +
                        if (top.donor == RfCardDonor.MERGED) "" else " (one donor)"
                val withMore = mine.firstOrNull { it.donor == MERGED_MORE && it.status == "accepted" }?.result?.summary?.let {
                    "\n       with ${more.size} more cards (EN-DC / NR-CA only): LTE ${it.lteBefore}→${it.lteAfter}  " +
                        "EN-DC ${it.endc?.endcBefore}→${it.endc?.endcAfter}  NR-CA ${it.nrca?.nrcaBefore}→${it.nrca?.nrcaAfter}"
                }.orEmpty()
                val withNew = mine.firstOrNull { it.donor == MERGED_NEW && it.status == "accepted" }?.result?.summary?.let {
                    "\n       of those, only combos of bands the phone's cards do not combine: " +
                        "EN-DC ${it.endc?.endcBefore}→${it.endc?.endcAfter}  NR-CA ${it.nrca?.nrcaBefore}→${it.nrca?.nrcaAfter}"
                }.orEmpty() + mine.firstOrNull { it.donor == MERGED_SOME && it.status == "accepted" }?.let {
                    "\n       the rest falls into ${it.note.substringAfterLast("; ")} by its bands; every other one given back: " +
                        "EN-DC ${it.result?.summary?.endc?.endcAfter}  NR-CA ${it.result?.summary?.nrca?.nrcaAfter}"
                }.orEmpty()
                "%-6s donors %2d/%2d  best %-6s %s  failures %d".format(
                    base, accepted.size, cards.size - 1, mine.firstOrNull { it.rank == 1 }?.donor ?: "-", after, mine.count { it.status == "FAIL" },
                ) + withMore + withNew
            }
            val failures = rows.filter { it.status == "FAIL" }
            val summary = buildString {
                appendLine("$root: ${cards.size} cards, ${bases.size} bases, ${rows.size} builds, ${failures.size} failures, %.1f s".format(seconds))
                if (unread.isNotEmpty()) appendLine("card files the app does not take: $unread")
                if (unpicked.isNotEmpty()) appendLine("versions left for another of the same card: $unpicked")
                notBuilt(cards.values)?.let(::appendLine)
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

    @Test
    fun everyLegacyCardAsTheBase() {
        val root = System.getenv("RFCARD_VERIFY").orEmpty().trim()
        assumeTrue("RFCARD_VERIFY is not set; the card set check skips", root.isNotEmpty())
        val files = File(root).walkTopDown().filter { it.isFile && it.parentFile?.name == "so" && RfCardLegacy.cardOf(it.name) != null }
            .associate { RfCardLegacy.cardOf(it.name)!! to it.readBytes() }.toSortedMap()
        assumeTrue("no modem_pr/so/<hwid>_<x>_<y>.mbn under $root", files.isNotEmpty())
        val bases = System.getenv("RFCARD_VERIFY_BASES").orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
            .ifEmpty { files.keys.toList() }
        val out = File(System.getenv("RFCARD_VERIFY_OUT").orEmpty().ifEmpty { "build/cardset-verify" }).apply { mkdirs() }
        val started = System.nanoTime()
        val pool = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors())
        try {
            val parsed = files.mapValues { RfCardLegacy.Card(it.value) }
            val noops = parsed.filter { (id, card) -> !card.rebuild(card.records, card.bgDescriptors).blob.contentEquals(files.getValue(id)) || !card.hashesValid() }.keys
            val jobs = bases.map { base ->
                pool.submit(Callable {
                    val rows = mutableListOf<List<String>>()
                    fun add(donor: String, build: RfCardLegacy.Build?, status: String, note: String) {
                        rows += listOf(base, donor, status, build?.lteBefore?.toString().orEmpty(), build?.lteAfter?.toString().orEmpty(),
                            build?.bgBefore?.toString().orEmpty(), build?.bgAfter?.toString().orEmpty(), build?.added?.toString().orEmpty(),
                            build?.skipped?.toString().orEmpty(), build?.outputSha256.orEmpty(), note)
                    }
                    fun judge(donor: String, build: RfCardLegacy.Build) = when {
                        build.accepted -> add(donor, build, "accepted", "")
                        build.rejection == "nothing to build" -> add(donor, build, "nothing", build.rejectedDonors.values.joinToString())
                        else -> add(donor, build, "FAIL", build.rejection ?: build.checks.filter { !it.passed }.joinToString { it.name + ": " + it.detail })
                    }
                    val singles = files.keys.filter { it != base }.associateWith { donor ->
                        try {
                            RfCardLegacy.merge(base, parsed.getValue(base), listOf(donor to parsed.getValue(donor)), null, true).also { judge(donor, it) }
                        } catch (error: Exception) {
                            add(donor, null, "FAIL", "${error.javaClass.simpleName}: ${error.message}"); null
                        }
                    }
                    val ranked = singles.filterValues { it?.accepted == true }.entries
                        .sortedWith(compareBy({ -it.value!!.added }, { it.value!!.bgAfter - it.value!!.bgBefore }, { it.key }))
                    if (ranked.size >= 2) {
                        try {
                            val merged = RfCardLegacy.merge(base, parsed.getValue(base), ranked.map { it.key to parsed.getValue(it.key) }, null, true)
                            if (merged.accepted && merged.lteAfter < ranked.first().value!!.lteAfter) add(RfCardLegacy.MERGED, merged, "FAIL", "merged LTE ${merged.lteAfter} < best single")
                            else judge(RfCardLegacy.MERGED, merged)
                        } catch (error: Exception) {
                            add(RfCardLegacy.MERGED, null, "FAIL", "${error.javaClass.simpleName}: ${error.message}")
                        }
                    }
                    rows
                })
            }
            val rows = jobs.flatMap { it.get() }
            val seconds = (System.nanoTime() - started) / 1e9
            File(out, "legacy-report.tsv").writeText(
                (listOf("base\tdonor\tstatus\tlte_before\tlte_after\tbg_before\tbg_after\tadded\tskipped\tsha256\tnote") +
                    rows.map { r -> r.joinToString("\t") { it.replace('\t', ' ').replace('\n', ' ') } }).joinToString("\n") + "\n",
            )
            val failures = rows.filter { it[2] == "FAIL" }
            val summary = buildString {
                appendLine("$root: ${files.size} legacy cards, ${bases.size} bases, ${rows.size} builds, ${failures.size} failures, no-op/hash failures ${noops.size}, %.1f s".format(seconds))
                for (base in bases) {
                    val mine = rows.filter { it[0] == base }
                    val top = mine.firstOrNull { it[1] == RfCardLegacy.MERGED } ?: mine.filter { it[2] == "accepted" }.maxByOrNull { it[7].toInt() }
                    appendLine("%-8s donors %2d/%2d  %s".format(base, mine.count { it[2] == "accepted" && it[1] != RfCardLegacy.MERGED }, files.size - 1,
                        top?.let { "LTE ${it[3]}→${it[4]}  bg ${it[5]}→${it[6]}" + if (it[1] == RfCardLegacy.MERGED) " (merged)" else " (${it[1]})" } ?: "nothing to add"))
                }
                noops.forEach { appendLine("FAIL no-op or hashes: $it") }
                failures.take(50).forEach { appendLine("FAIL base ${it[0]} donor ${it[1]}: ${it[10]}") }
            }
            File(out, "legacy-summary.txt").writeText(summary)
            println(summary)
            assertTrue("${failures.size} failing legacy build(s), see ${File(out, "legacy-summary.txt").absolutePath}", failures.isEmpty() && noops.isEmpty())
        } finally {
            pool.shutdownNow()
        }
    }
}
