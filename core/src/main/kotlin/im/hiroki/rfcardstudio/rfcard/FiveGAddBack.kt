package im.hiroki.rfcardstudio.rfcard

/**
 * An experiment on a phone: which of the combos of another phone's cards its modem runs, found by giving them back some
 * at a time.
 *
 * [RfCardGenerator.generate] with fiveGNewBandsOnly leaves a build that changes nothing the phone's own cards give;
 * without it the other phone's cards add records of bands those cards combine too, and band groups they do not have.
 * A China OnePlus 15 on China Mobile SA crashed on n41 with them (2026-12-18), and no check tells which of 230 records
 * it was. What is left out falls into [groups] by its bands, and fiveGWholeBands gives any of them back whole.
 *
 * [run] does it on a [Bench], the phone: it writes the build without any of them (the baseline) and sees that the
 * modem runs it, then follows a [Plan] that tries the groups by halves, and at the end leaves the build of what passed.
 * What it can tell is narrow, and it says no more than that:
 *
 * - A trial passes when the modem did not crash by itself in two restarts and each SIM came back to what it was
 *   registered on at the baseline. That is "nothing wrong seen here, now": the network need not have configured any of
 *   the combos tried, and Android does not say which bands it aggregates.
 * - A trial that could not be watched (the modem did not come back, the registration could not be read, the
 *   registration changed for the kept build too) is inconclusive. It is tried once more and never counted either way.
 * - A group that fails is one that failed together with what was kept then, which is written down with it. Tried again
 *   alone on the baseline it may pass: then two groups do not go together, and which of them is at fault is not known.
 */
object FiveGAddBack {

    /**
     * The records the other phone's cards add for one set of bands: [bands] as [RfCardEndc.bandSetName] has it
     * ("n28+n41", "b3+n41"), how many EN-DC and NR-CA records, and their names ("n41C-n28A").
     */
    class Group(val bands: String, val endc: Int, val nrca: Int, val names: List<String>) {
        val records get() = endc + nrca
    }

    private fun records(raw: ByteArray, nrca: Boolean): List<Pair<List<ByteKey>, ByteKey>> {
        if (!(if (nrca) RfCardNrca.hasNrca(raw) else RfCardEndc.hasEndc(raw))) return emptyList()
        val rrc = RfCardEndc.Rrc(field(protobufFields(raw), 7).valueBytes, if (nrca) RfCardEndc.NRCA_RRC else RfCardEndc.ENDC_RRC)
        return rrc.refs.indices.map(rrc::record)
    }

    /**
     * The bands of which [whole] (the build with the other phone's cards) and [kept] (the same with fiveGNewBandsOnly)
     * do not hold the same records, with the records only [whole] has: NR-CA first, then EN-DC, each in the order of
     * their names. Where the other phone's cards give two records alike but for a band group, [whole] holds the first
     * and [kept] the one made of the phone's band groups: those bands are a group too. Both are decompressed RES.
     */
    fun groups(kept: ByteArray, whole: ByteArray): List<Group> = listOf(true, false).flatMap { nrca ->
        val before = records(kept, nrca).groupBy { RfCardEndc.bandSet(it.first) }
        records(whole, nrca).groupBy { RfCardEndc.bandSet(it.first) }.mapNotNull { (bands, mine) ->
            val left = before[bands].orEmpty().toMutableList()
            val more = mine.filter { !left.remove(it) }
            if (more.isEmpty()) return@mapNotNull null
            val names = more.map { if (nrca) RfCardNrca.nrcaName(it.first) else RfCardEndc.recordName(it.first) }.distinct()
            Group(RfCardEndc.bandSetName(bands), if (nrca) 0 else more.size, if (nrca) more.size else 0, names)
        }.sortedBy { it.bands }
    }

    /** [Group.bands] of each of [groups] as fiveGWholeBands takes them. */
    fun wholeBands(groups: Collection<String>): Set<Set<Pair<Int, Int>>> = groups.map(RfCardEndc::parseBandSet).toSet()

    // What each SIM's data is registered on: SIM slot → the technology and its bands ("NR 41", "LTE 3"), empty while
    // it is not registered.

    /** Whether a SIM of [serving] is registered. */
    fun registered(serving: Map<Int, String>): Boolean = serving.values.any { it.isNotEmpty() }

    /**
     * Whether every SIM that was registered in [before] is back in [now] on the same technology, and, where that is
     * NR, on the same bands. An LTE band is not held to: phones move between a network's LTE bands by themselves.
     */
    fun back(before: Map<Int, String>, now: Map<Int, String>): Boolean = before.filterValues { it.isNotEmpty() }.all { (slot, was) ->
        val on = now[slot].orEmpty()
        if (was.startsWith("NR")) on == was else on.substringBefore(' ') == was.substringBefore(' ')
    }

    /** "SIM 1 NR 41, SIM 2 LTE 3"; a SIM that is not registered reads "none". */
    fun servingText(serving: Map<Int, String>?): String = serving?.toSortedMap()?.entries
        ?.joinToString(", ") { (slot, on) -> "SIM ${slot + 1} ${on.ifEmpty { "none" }}" }?.ifEmpty { "no SIM" } ?: "not read"

    /** What came of trying a build. */
    enum class Verdict { PASSED, FAILED, INCONCLUSIVE }

    /** What a failure was: the modem crashed by itself, or the registration did not come back while the kept build's did. */
    enum class Cause { CRASH, REGISTRATION }

    /**
     * A group left out: it failed for [cause] in a build that held [with] besides it. [alone] is how it then did by
     * itself on the baseline: FAILED, it does not run on this phone here; PASSED, it runs alone, so it and something
     * of [with] do not go together; null or INCONCLUSIVE, not known.
     */
    class Out(val group: String, val cause: Cause, val with: List<String>, alone: Verdict?) {
        var alone: Verdict? = alone
            internal set
    }

    /** One build to try: [groups] on top of [with]; [alone] for a group tried again by itself. */
    class Step(val alone: Boolean, val groups: List<String>, val with: List<String>)

    /**
     * Which groups to try next, by halves. A batch that passes is kept whole, a batch that fails is split in two, and a
     * group that fails by itself in a batch is left out ([Out]) with what was kept then. With nothing wrong that is one
     * trial; with one bad group among a hundred, some fifteen. An inconclusive trial is tried once more; a second one,
     * or the fourth of the test, stops it ([stopped]). When every group is decided, those left out are tried again
     * alone on the baseline, [SOLO] of them at most, to tell a group that never runs from two that do not go together.
     * No more than [limit] trials are made in all. It is kept as [text] between trials, so that a test goes on after the
     * app or the phone was restarted.
     */
    class Plan private constructor(
        kept: List<String>,
        out: List<Out>,
        queue: List<List<String>>,
        trials: Int,
        private var retries: Int,
        private var unclear: Int,
        stopped: String?,
        private val limit: Int,
    ) {
        constructor(groups: List<String>, limit: Int = LIMIT) :
            this(emptyList(), emptyList(), if (groups.isEmpty()) emptyList() else listOf(groups), 0, 0, 0, null, limit)

        private val keptNow = kept.toMutableList()
        private val outNow = out.toMutableList()
        private val queue = ArrayDeque(queue)

        /** The groups that passed, alone or in a batch: the build to stay with. */
        val kept: List<String> get() = keptNow

        /** The groups left out. */
        val out: List<Out> get() = outNow

        /** The trials done, inconclusive ones too. */
        var trials = trials
            private set

        /** Why the test stopped before every group was decided; null while it goes on or when it went through. */
        var stopped: String? = stopped
            private set

        /** The groups not tried, or tried only in a batch that failed. They stay out. */
        val undecided: List<String> get() = queue.flatten()

        /** Every group of the plan, decided or not. */
        val groups: Set<String> get() = (keptNow + outNow.map { it.group } + queue.flatten()).toSet()

        private fun solo(): Out? = outNow.take(SOLO).firstOrNull { it.alone == null }

        /** The build to try; null when the test is over. */
        fun next(): Step? {
            if (stopped != null) return null
            if (queue.isEmpty() && solo() == null) return null
            if (trials >= limit) {
                stopped = "the limit of $limit trials"
                return null
            }
            return queue.firstOrNull()?.let { Step(false, it, keptNow.toList()) } ?: Step(true, listOf(solo()!!.group), emptyList())
        }

        /** The modem ran the build of [next]. */
        fun passed() {
            trials++
            retries = 0
            if (queue.isNotEmpty()) keptNow += queue.removeFirst() else solo()!!.alone = Verdict.PASSED
        }

        /** It did not: a batch is split in two, the first half first; a single group is left out. */
        fun failed(cause: Cause) {
            trials++
            retries = 0
            if (queue.isEmpty()) {
                solo()!!.alone = Verdict.FAILED
                return
            }
            val batch = queue.removeFirst()
            if (batch.size > 1) {
                val half = (batch.size + 1) / 2
                queue.addFirst(batch.drop(half))
                queue.addFirst(batch.take(half))
            } else {
                // With nothing kept, the build was the baseline and this group: it has been tried alone already.
                outNow += Out(batch[0], cause, keptNow.toList(), if (keptNow.isEmpty()) Verdict.FAILED else null)
            }
        }

        /**
         * The trial told nothing. The same build is tried once more; a second time in a row, or the fourth of the
         * test, stops it. A group tried again alone is left as not known instead.
         */
        fun inconclusive() {
            trials++
            unclear++
            if (queue.isEmpty()) {
                solo()!!.alone = Verdict.INCONCLUSIVE
                retries = 0
            } else if (++retries > RETRIES) {
                stopped = "two trials in a row told nothing"
            }
            if (unclear >= UNCLEAR && stopped == null) stopped = "$UNCLEAR trials told nothing"
        }

        /** Stops here for [reason]: what is undecided stays out. */
        fun stop(reason: String) {
            if (stopped == null) stopped = reason
        }

        /** One line each: the counts, why it stopped, the groups kept, each group left out, each batch waiting. */
        fun text(): String = (
            listOf("trials $trials $retries $unclear $limit", "stopped ${stopped.orEmpty()}", "kept " + keptNow.joinToString(" ")) +
                outNow.map { "out ${it.group} ${it.cause} ${it.alone ?: "-"} " + it.with.joinToString(" ") } +
                queue.map { "batch " + it.joinToString(" ") }
            ).joinToString("\n")

        companion object {
            /** The trials of one test at most: each is two restarts of the modem or more. */
            const val LIMIT = 40
            private const val RETRIES = 1
            private const val UNCLEAR = 4

            /** The groups left out that are tried again alone, at most. */
            const val SOLO = 4

            /** [text] read back; null when it is not one. */
            fun parse(text: String): Plan? = runCatching {
                val lines = text.lines().filter { it.isNotBlank() }
                fun rest(line: String, word: String) = line.also { require(it.startsWith(word)) }.removePrefix(word).trim()
                fun names(words: String) = words.split(' ').filter { it.isNotEmpty() }.onEach { RfCardEndc.parseBandSet(it) }
                val counts = rest(lines[0], "trials").split(' ').map { it.toInt().also { n -> require(n >= 0) } }.also { require(it.size == 4) }
                val stopped = rest(lines[1], "stopped").ifEmpty { null }
                val kept = names(rest(lines[2], "kept"))
                val more = lines.drop(3)
                val out = more.filter { it.startsWith("out ") }.map { line ->
                    val words = rest(line, "out").split(' ')
                    Out(names(words[0]).single(), Cause.valueOf(words[1]), names(words.drop(3).joinToString(" ")), words[2].takeIf { it != "-" }?.let(Verdict::valueOf))
                }
                val queue = more.filter { !it.startsWith("out ") }.map { names(rest(it, "batch")).also { batch -> require(batch.isNotEmpty()) } }
                Plan(kept, out, queue, counts[0], counts[1], counts[2], stopped, counts[3])
            }.getOrNull()
        }
    }

    /**
     * What one restart of the modem showed: why it crashed by itself ([crashes]; the restart the app asks for is not
     * among them), what each SIM came back to ([serving], null when it could not be read), the carriers Android shows
     * ([carriers], as much as it tells), and [problem] when the modem could not be watched at all.
     */
    class Seen(
        val crashes: List<String>,
        val serving: Map<Int, String>?,
        val carriers: List<String> = emptyList(),
        val problem: String? = null,
        val seconds: Int = 0,
    )

    /** The phone the experiment runs on. */
    interface Bench {
        /**
         * Writes the build that gives [groups] back (none: the baseline); with null, puts back what was in place
         * before the test. Returns the SHA-256 of what was written, "" when the override was removed.
         */
        fun write(groups: List<String>?): String

        /** Restarts the modem and watches it. */
        fun watch(): Seen

        /** The person asked to stop. */
        fun stopAsked(): Boolean

        /** Milliseconds since 1970. */
        fun now(): Long

        /**
         * Keeps the test as it stands: [plan] ([Plan.text], null before there is one), the [baseline] registration,
         * and one more [record] of the history, a JSON object.
         */
        fun keep(plan: String?, baseline: Map<Int, String>?, record: String)

        /** What is being done: [phase] on [step] of [plan]. */
        fun show(phase: Phase, plan: Plan?, step: Step?)
    }

    enum class Phase { BASELINE, WRITING, WATCHING, RECHECKING, FINISHING }

    /** A test that broke off, to go on with. */
    class Saved(val plan: Plan, val baseline: Map<Int, String>, val records: Int)

    /**
     * How a test ended. [reason]: [COMPLETED], or why it stopped. [plan] is null when the baseline did not hold: then
     * nothing was tried and what was in place before is back. [verified]: the build left in place was watched running
     * as the last thing done; false when it then showed something wrong.
     */
    class Outcome(val reason: String, val plan: Plan?, val baseline: Map<Int, String>?, val verified: Boolean)

    const val COMPLETED = "completed"
    const val BASELINE_CRASHED = "the modem crashed by itself on the baseline"
    const val BASELINE_UNSEEN = "the baseline could not be watched"

    /** The restarts without a crash, registered as at the baseline, that a build passes on. */
    private const val CLEAN = 2

    /**
     * Runs the test on [bench] over [groups]; with [saved], goes on with one that broke off, and with [end], only
     * leaves the build of what has passed so far. Every step goes to [Bench.keep] before the next one starts.
     */
    fun run(bench: Bench, groups: List<String>, saved: Saved? = null, end: Boolean = false): Outcome {
        var number = saved?.records ?: 0
        var plan = saved?.plan
        var baseline = saved?.baseline
        // The groups the build in place gives back, null while that is not known; and whether it was last watched
        // running as at the baseline.
        var inPlace: List<String>? = null
        var good = false
        fun record(step: String, with: List<String>, batch: List<String>, applied: List<String>?, sha: String, seen: List<Seen>, verdict: Verdict?, basis: String) {
            bench.keep(
                plan?.text(), baseline,
                Json.encode(
                    linkedMapOf(
                        "number" to ++number, "time" to java.time.Instant.ofEpochMilli(bench.now()).toString(), "step" to step,
                        "kept" to with, "batch" to batch, "applied" to applied, "sha256" to sha,
                        "restarts" to seen.map {
                            linkedMapOf(
                                "crashes" to it.crashes, "serving" to it.serving?.mapKeys { (slot, _) -> "sim${slot + 1}" },
                                "carriers" to it.carriers, "problem" to it.problem, "seconds" to it.seconds,
                            )
                        },
                        "verdict" to verdict?.name, "basis" to basis,
                    ),
                ),
            )
        }

        if (plan == null || baseline == null) {
            bench.show(Phase.BASELINE, null, null)
            val sha = bench.write(emptyList())
            val seen = ArrayList<Seen>()
            while (seen.size < CLEAN) {
                seen += bench.watch()
                if (seen.last().let { it.crashes.isNotEmpty() || it.problem != null || it.serving == null }) break
            }
            val last = seen.last()
            val (reason, basis) = when {
                seen.any { it.crashes.isNotEmpty() } -> BASELINE_CRASHED to "the modem crashed by itself with none of the groups in the build, so they are not what it crashes on"
                last.problem != null || last.serving == null -> BASELINE_UNSEEN to (last.problem ?: "the registration could not be read")
                !registered(last.serving) -> BASELINE_UNSEEN to "no SIM was registered, so no network asked the modem for anything"
                !back(seen[0].serving!!, last.serving) || !back(last.serving, seen[0].serving!!) ->
                    BASELINE_UNSEEN to "the same build registered on ${servingText(seen[0].serving)}, then on ${servingText(last.serving)}: nothing to compare with"
                else -> null to "no crash in $CLEAN restarts, registered on ${servingText(last.serving)}"
            }
            if (reason != null) {
                record("baseline", emptyList(), emptyList(), emptyList(), sha, seen, if (reason == BASELINE_CRASHED) Verdict.FAILED else Verdict.INCONCLUSIVE, basis)
                // Not a build to leave a person with: what was there before goes back, unverified as it is.
                val before = bench.write(null)
                record("restore", emptyList(), emptyList(), null, before, emptyList(), null, "what was in place before the test is back; it was not tried")
                return Outcome(reason, null, null, false)
            }
            baseline = last.serving!!
            plan = Plan(groups)
            inPlace = emptyList()
            good = true
            record("baseline", emptyList(), emptyList(), emptyList(), sha, seen, Verdict.PASSED, basis)
        }
        val base = baseline
        if (end) plan.stop("ended without going on")

        while (true) {
            if (bench.stopAsked()) plan.stop("stopped by the person")
            val step = plan.next() ?: break
            val applied = step.with + step.groups
            bench.show(Phase.WRITING, plan, step)
            val sha = bench.write(applied)
            inPlace = applied
            good = false
            bench.show(Phase.WATCHING, plan, step)
            val seen = ArrayList<Seen>()
            var clean = 0
            var odd = 0
            var verdict: Verdict? = null
            var cause = Cause.CRASH
            var basis = ""
            while (verdict == null) {
                val now = bench.watch().also(seen::add)
                when {
                    now.crashes.isNotEmpty() -> {
                        verdict = Verdict.FAILED
                        basis = "the modem crashed by itself ${now.crashes.size} times"
                    }
                    now.problem != null || now.serving == null -> {
                        verdict = Verdict.INCONCLUSIVE
                        basis = now.problem ?: "the registration could not be read"
                    }
                    back(base, now.serving) -> if (++clean == CLEAN) {
                        verdict = Verdict.PASSED
                        basis = "no crash in $CLEAN restarts, registered as at the baseline; whether the network used any of these combos is not seen"
                    }
                    ++odd == CLEAN -> {
                        // Not back twice. The build of what was kept is tried again: was it this batch, or the day?
                        bench.show(Phase.RECHECKING, plan, step)
                        bench.write(step.with)
                        inPlace = step.with
                        val again = bench.watch().also(seen::add)
                        val was = "registered on ${servingText(now.serving)}, not ${servingText(base)}, twice"
                        when {
                            again.crashes.isNotEmpty() -> {
                                verdict = Verdict.INCONCLUSIVE
                                basis = "$was; then the build without the batch, which had passed, crashed"
                            }
                            again.problem != null || again.serving == null -> {
                                verdict = Verdict.INCONCLUSIVE
                                basis = "$was; the build without the batch could not be watched: ${again.problem ?: "registration not read"}"
                            }
                            back(base, again.serving) -> {
                                good = true
                                verdict = Verdict.FAILED
                                cause = Cause.REGISTRATION
                                basis = "$was; the build without the batch came back to it right after"
                            }
                            else -> {
                                verdict = Verdict.INCONCLUSIVE
                                basis = "$was, and so did the build without the batch (${servingText(again.serving)}): the conditions changed"
                            }
                        }
                    }
                }
            }
            when (verdict) {
                Verdict.PASSED -> {
                    good = true
                    plan.passed()
                }
                Verdict.FAILED -> plan.failed(cause)
                Verdict.INCONCLUSIVE -> plan.inconclusive()
            }
            record(if (step.alone) "alone" else "batch", step.with, step.groups, applied, sha, seen, verdict, basis)
        }

        // The build of what passed stays. Unless it is the one in place and was watched last, it is written and watched.
        bench.show(Phase.FINISHING, plan, null)
        var verified = true
        if (inPlace != plan.kept || !good) {
            val sha = bench.write(plan.kept)
            val seen = bench.watch()
            verified = seen.crashes.isEmpty() && seen.problem == null && seen.serving != null && back(base, seen.serving)
            record(
                "final", plan.kept, emptyList(), plan.kept, sha, listOf(seen), if (verified) Verdict.PASSED else Verdict.INCONCLUSIVE,
                if (verified) "the build left in place: no crash in one restart, registered as at the baseline"
                else "the build left in place did not come back as it had: " + (seen.problem ?: if (seen.crashes.isNotEmpty()) "the modem crashed by itself" else servingText(seen.serving)),
            )
        }
        return Outcome(plan.stopped ?: COMPLETED, plan, base, verified)
    }

    /** JSON of maps, lists, strings, numbers, booleans and null, for the history; nothing reads it back here. */
    object Json {
        fun encode(value: Any?): String = StringBuilder().also { write(it, value) }.toString()

        private fun write(out: StringBuilder, value: Any?) {
            when (value) {
                null -> out.append("null")
                is Boolean, is Int, is Long -> out.append(value.toString())
                is Number -> out.append(value.toDouble().let { if (it.isFinite()) it.toString() else "null" })
                is Map<*, *> -> {
                    out.append('{')
                    value.entries.forEachIndexed { i, (key, item) ->
                        if (i > 0) out.append(',')
                        text(out, key.toString())
                        out.append(':')
                        write(out, item)
                    }
                    out.append('}')
                }
                is Iterable<*> -> {
                    out.append('[')
                    value.forEachIndexed { i, item ->
                        if (i > 0) out.append(',')
                        write(out, item)
                    }
                    out.append(']')
                }
                else -> text(out, value.toString())
            }
        }

        private fun text(out: StringBuilder, value: String) {
            out.append('"')
            for (c in value) when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                c == '\t' -> out.append("\\t")
                c < ' ' -> out.append("\\u%04x".format(c.code))
                else -> out.append(c)
            }
            out.append('"')
        }
    }
}
