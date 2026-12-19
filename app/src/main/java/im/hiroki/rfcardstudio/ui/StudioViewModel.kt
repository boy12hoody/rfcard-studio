package im.hiroki.rfcardstudio.ui

import android.app.Application
import android.os.Build
import im.hiroki.rfcardstudio.BuildConfig
import androidx.lifecycle.AndroidViewModel
import im.hiroki.rfcardstudio.modem.Chip
import im.hiroki.rfcardstudio.modem.DiagnosticReport
import im.hiroki.rfcardstudio.modem.PhoneCards
import im.hiroki.rfcardstudio.modem.ModemCrashes
import im.hiroki.rfcardstudio.modem.ModemHelper
import im.hiroki.rfcardstudio.modem.ModemRestart
import im.hiroki.rfcardstudio.modem.PartitionBackups
import im.hiroki.rfcardstudio.modem.PhoneHardware
import im.hiroki.rfcardstudio.modem.StudioError
import im.hiroki.rfcardstudio.modem.RootShell
import im.hiroki.rfcardstudio.modem.Serving
import im.hiroki.rfcardstudio.nvbk.BandRange
import im.hiroki.rfcardstudio.nvbk.NvbkModule
import im.hiroki.rfcardstudio.nvbk.OemNvbk
import im.hiroki.rfcardstudio.nvbk.SubbandCheck
import im.hiroki.rfcardstudio.nvbk.UpperB28
import im.hiroki.rfcardstudio.rfcard.ChinaPhone
import im.hiroki.rfcardstudio.rfcard.FiveGAddBack
import im.hiroki.rfcardstudio.rfcard.FiveGPack
import im.hiroki.rfcardstudio.rfcard.RfCardDonor
import im.hiroki.rfcardstudio.rfcard.RfCardGenerator
import im.hiroki.rfcardstudio.rfcard.RfCardInspect
import im.hiroki.rfcardstudio.rfcard.RfCardLegacy
import im.hiroki.rfcardstudio.rfcard.RfCardMbn
import im.hiroki.rfcardstudio.rfcard.RfCardOverride
import im.hiroki.rfcardstudio.rfcard.RfCardPhone
import im.hiroki.rfcardstudio.rfcard.RfCardRffe
import im.hiroki.rfcardstudio.rfcard.RfCardSubband
import im.hiroki.rfcardstudio.rfcard.RfCardZlib
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** What is being done now; one thing at a time. */
enum class Step { CHECKING, BUILDING, BACKING_UP, WRITING, REMOVING, RESTARTING, SAVING, PREPARING, INSPECTING, TESTING }

/**
 * The B28 / n28 sub-bands ([RfCardSubband]): twin paths that need calibration the modem restores from patched NV
 * backups ([NvbkModule]). [unsupported] says why this phone cannot have them; else [module] is where the calibration
 * stands, and the pair may carry the sub-bands only while it is ACTIVE.
 */
class Subband(
    val unsupported: String?,
    val module: NvbkModule.Status?,
    /** The card the sub-bands come from. */
    val donor: String?,
    val twins: Map<Int, Int>?,
    /** The pair in place carries the sub-bands. */
    val inPlace: Boolean,
    /**
     * The phone's hardware is one the calibration was tried on ([PhoneHardware.subbandVerified]); on any other the
     * check ([StudioViewModel.checkSubbands]) comes first, and the module is offered once it finds nothing in the way.
     */
    val verified: Boolean = true,
    /** The hardware model ([PhoneHardware.model]). */
    val hardware: String? = null,
    /** What the modem's settings limit B28 to ([BandRange]); it searches nothing above. Null when they do not. */
    val limit: BandRange.Entry? = null,
    /**
     * The phone's China hardware receives band 28's upper half but cannot transmit there ([PhoneHardware.china]): the
     * sub-bands come as a secondary carrier only, with that half's channels kept from being the main one ([UpperB28]).
     */
    val secondaryOnly: Boolean = false,
    /**
     * Root is not there while the phone starts ([PhoneHardware.bar]): nothing of the sub-bands is offered, and a
     * module from before can only be removed.
     */
    val bar: PhoneHardware.Bar? = null,
) {
    val active get() = unsupported == null && bar == null && module?.state == NvbkModule.State.ACTIVE
}

/** A sub-band compatibility check ([SubbandCheck]), its JSON, and where that was saved. */
class SubbandCheckDone(val report: SubbandCheck.Report, val json: String, val path: String)

/** What the sub-bands are built from ([RfCardSubband.pickDonor]). */
internal typealias SubbandSource = RfCardSubband.Source

/** The phone's card and what the modem's file system holds for it. */
class Phone(
    val card: String,
    val scan: ByteArray,
    val stockRes: ByteArray,
    val stockCmn: ByteArray,
    val stock: RfCardInspect.Contents,
    val inPlace: RfCardInspect.InPlace,
    /** The res in place, to tell whether a build is what the phone has already. */
    val res: ByteArray?,
    /** The cmn in place. */
    val cmn: ByteArray?,
    /** Whether the kernel restarts the modem alone; else the phone has to be restarted. */
    val restartsModem: Boolean,
    /** Null where the phone has no OPLUS NV backups. */
    val subband: Subband? = null,
    val builtInPack: FiveGPack? = null,
)

/** A build picked to look at, not written yet. */
class Preview(
    val candidate: RfCardDonor.Candidate,
    val contents: RfCardInspect.Contents,
    /** It is what the phone has already. */
    val same: Boolean,
    /** The pair to write: the build's res, and the stock cmn; with the sub-bands, both carry them. */
    val res: ByteArray,
    val cmn: ByteArray,
    val subBands: Boolean,
)

/** What the build takes: every LTE CA combo of the phone's other cards that its paths can carry, always; these add to it. */
data class Options(
    val ulCa: Boolean = RfCardGenerator.DEFAULT_UL_CA,
    val lowerMimo: Boolean = RfCardGenerator.DEFAULT_LOWER_MIMO,
    val endc: Boolean = RfCardGenerator.DEFAULT_ENDC,
    val nrca: Boolean = RfCardGenerator.DEFAULT_NRCA,
    /** Add the B28 / n28 sub-bands; only while their calibration is in place. */
    val subBands: Boolean = false,
    /** 只在「全部合併」時用內建資料補上 EN-DC 和 NR-CA。 */
    val useBuiltInPack: Boolean = false,
)

sealed interface Notice {
    /**
     * Done; [restarted] false: it takes effect once the phone restarts. [synced] false: flash not confirmed. [crashes]:
     * why the modem crashed by itself after the restart, before it stayed up.
     */
    class Done(val what: What, val restarted: Boolean, val synced: Boolean, val crashes: List<String> = emptyList()) : Notice
    class Failed(val kind: StudioError.Kind?, val detail: String) : Notice
    enum class What { MODIFIED, STOCK, REMOVED, RESTARTED, SUBBAND_INSTALLED, SUBBAND_REMOVED, CHANNELS }
}

/**
 * The test that finds which of the built-in 5G combos this phone's modem cannot run ([FiveGAddBack]). It is for China
 * hardware with a China SIM in it while the switch is on ([UiState.canAddBack]): asked after the modem crashed by
 * itself on a build with them, or from the settings. A China OnePlus 15 on China Mobile SA crashed on n41 with them
 * (2026-12-18), and nothing read from the cards tells which of them it was.
 */
sealed interface AddBack {
    /** Asked whether to run it; the modem crashed by itself [crashes] times after the write, 0 when asked from the settings. */
    data class Offer(val crashes: Int) : AddBack

    /** A test broke off, with the app or the phone restarted: [trials] done, [undecided] groups not decided. */
    data class Interrupted(val trials: Int, val undecided: Int, val report: ReportDone? = null) : AddBack

    /**
     * [phase] of trial [trial] (null: the builds are being made): [batch] of [groups] groups on top of what passed, or
     * one of them [alone]; [undecided] are not decided yet.
     */
    data class Running(
        val phase: FiveGAddBack.Phase?,
        val trial: Int = 0,
        val groups: Int = 0,
        val undecided: Int = 0,
        val batch: Int = 0,
        val alone: Boolean = false,
        val stopping: Boolean = false,
    ) : AddBack

    /**
     * Over ([FiveGAddBack.Outcome]). [reason]: [FiveGAddBack.COMPLETED], or why it stopped; [kept] of [groups] groups
     * are back, [out] failed and [undecided] were not decided, and both stay out. With no baseline ([baseline] false)
     * nothing was tried and what was in place before is back. [verified]: the build left in place was watched running
     * as the last thing done. [report]: where the record was saved.
     */
    class Finished(
        val reason: String,
        val baseline: Boolean,
        val groups: Int,
        val kept: Int,
        val out: List<FiveGAddBack.Out>,
        val undecided: Int,
        val trials: Int,
        val verified: Boolean,
        val report: ReportDone,
    ) : AddBack
}

/**
 * An SM8650 phone ([RfCardLegacy]): its cards are ELF files the modem fetches over TFTP, not /rfc/ DATs. A card is
 * built and checked here and can be saved to the app's folder; nothing is written to the phone, because whether the
 * modem loads a changed file, and how to serve it one, is not known.
 */
data class Legacy(
    /** Card id ("511_0_0") → path on the phone. */
    val cards: Map<String, String>,
    /** The card the RF scan names, when it was read and the phone has that file. */
    val scanCard: String?,
    /** Why the scan gave no card; null when it did. */
    val scanProblem: String?,
    /** The card taken as the phone's. */
    val base: String?,
    val choice: RfCardLegacy.Choice? = null,
    /** The build shown: [RfCardLegacy.Choice.merged] or the best single donor's until another is picked. */
    val shown: RfCardLegacy.Build? = null,
    /** Where [shown] was saved. */
    val saved: String? = null,
)

data class UiState(
    val step: Step? = Step.CHECKING,
    val phone: Phone? = null,
    val options: Options = Options(),
    val choice: RfCardDonor.Choice? = null,
    val preview: Preview? = null,
    val backup: PartitionBackups.Backup? = null,
    val notice: Notice? = null,
    /** A change the modem has not read yet. */
    val restartDue: Boolean = false,
    /** Set instead of [phone] on an SM8650 phone. */
    val legacy: Legacy? = null,
    /** The calibration module changed; it acts once the phone restarts. */
    val rebootDue: Boolean = false,
    /** The last read-only sub-band check on this phone. */
    val subbandCheck: SubbandCheckDone? = null,
    /** The upper B28 channels; null where [Subband.secondaryOnly] does not hold. */
    val channels: UpperB28.Channels? = null,
    /** The last report saved ([StudioViewModel.saveReport]), or why it was not. */
    val report: ReportDone? = null,
    /** China hardware with a China SIM in it ([ChinaPhone.newBandsOnly]), as last looked. */
    val chinaSim: Boolean = false,
    /**
     * The groups of built-in combos the last finished [AddBack] test left out on this card ([FiveGAddBack.Group.bands]),
     * which a build with a China SIM leaves out too; null while none has finished.
     */
    val held: List<String>? = null,
    val addBack: AddBack? = null,
) {
    /** The [AddBack] test can be asked for: China hardware with a China SIM, the built-in combos on, a modem that restarts alone. */
    val canAddBack: Boolean
        get() = chinaSim && phone?.builtInPack != null && phone.restartsModem && options.useBuiltInPack && (options.endc || options.nrca)
}

/** A report in Download/RFCardStudio ([DiagnosticReport]); [problem] instead when it could not be saved. */
class ReportDone(val saved: DiagnosticReport.Saved?, val problem: String = "")

/** After [ModemRestart.run] says the modem is up, a build is watched this long at least, and no longer than [WATCH_LATE_MS] for a SIM to come back. */
private const val WATCH_MS = 40_000L
private const val WATCH_LATE_MS = 90_000L

class StudioViewModel(private val app: Application) : AndroidViewModel(app) {
    private val backups = PartitionBackups(app)
    /** The switches as last set, so the app opens with them: a build is compared to the phone's with them. */
    private val saved = app.getSharedPreferences("options", android.content.Context.MODE_PRIVATE)
    private val current = MutableStateFlow(UiState(step = null, options = savedOptions()))

    /**
     * The SIMs' operators ([PhoneHardware.simOperators]). While the modem restarts there is none to read, and a build
     * then would take a China SIM for none: the ones last read stand in.
     */
    private fun simOperators(): String? {
        val read = PhoneHardware.simOperators()
        if (ChinaPhone.simsRead(read)) {
            if (read != saved.getString("sim_operators", null)) saved.edit().putString("sim_operators", read).apply()
            return read
        }
        return saved.getString("sim_operators", null)
    }

    // 保留數據機已有的頻點，另加 SIM 所在地區的已知頻點。重啟時可能暫時讀不到 SIM。
    private fun wantedChannels(files: Map<Int, ByteArray?>): List<Int> {
        val existing = UpperB28.channels(emptyList(), files).inPlace.values.flatten()
        val known = UpperB28.known(PhoneHardware.property("gsm.sim.operator.numeric"))
        return (existing + known).distinct().sorted().ifEmpty { current.value.channels?.wanted.orEmpty() }
    }

    private fun savedOptions() = Options().let { d ->
        Options(
            ulCa = saved.getBoolean("ul_ca", d.ulCa),
            lowerMimo = saved.getBoolean("lower_mimo", d.lowerMimo),
            endc = saved.getBoolean("endc", d.endc),
            nrca = saved.getBoolean("nrca", d.nrca),
            subBands = saved.getBoolean("sub_bands", d.subBands),
            useBuiltInPack = saved.getBoolean("more_cards", d.useBuiltInPack),
        )
    }

    private fun save(options: Options) = saved.edit()
        .putBoolean("ul_ca", options.ulCa)
        .putBoolean("lower_mimo", options.lowerMimo)
        .putBoolean("endc", options.endc)
        .putBoolean("nrca", options.nrca)
        .putBoolean("sub_bands", options.subBands)
        .putBoolean("more_cards", options.useBuiltInPack)
        .apply()

    /** Another phone's EN-DC and NR-CA combos, which come with the app. */
    private val pack by lazy { FiveGPack.parse(app.assets.open(FiveGPack.ASSET).use { it.readBytes() }.decodeToString()) }

    private fun compatiblePack(ids: Set<String>, stockRes: ByteArray) =
        pack.takeIf { it.fits(ids, RfCardZlib.decompress(stockRes, 5)) }

    val state: StateFlow<UiState> get() = current

    init {
        check()
    }

    /** Runs [block] as [step] unless something runs already. Outlives the screen: a write or restart is not cut short. */
    private fun run(step: Step, block: () -> Unit) {
        if (current.getAndUpdate { if (it.step != null) it else it.copy(step = step, notice = null) }.step != null) return
        work.launch {
            try {
                block()
            } catch (failure: Exception) {
                // A change that broke off may have left the files otherwise than shown.
                if (current.value.step.let { it == Step.WRITING || it == Step.REMOVING }) {
                    current.update { it.copy(restartDue = true) }
                    runCatching { look() }
                }
                current.update { it.copy(notice = noticeOf(failure)) }
            } finally {
                current.update { it.copy(step = null) }
            }
        }
    }

    private fun at(step: Step) = current.update { it.copy(step = step) }

    private fun noticeOf(failure: Throwable) =
        if (failure is StudioError) Notice.Failed(failure.kind, failure.detail)
        else Notice.Failed(null, failure.message ?: failure.javaClass.simpleName)

    fun check() = run(Step.CHECKING) { lookPatiently() }

    /**
     * [look], again after a pause where the modem gave no answer because it has just crashed or come back ([restarted]).
     * If it still gives none, the error says why it crashed.
     */
    private fun lookPatiently(restarted: Boolean = false) {
        for (left in 4 downTo 0) {
            try {
                return look()
            } catch (failure: StudioError) {
                if (failure.kind != StudioError.Kind.NO_ANSWER && failure.kind != StudioError.Kind.NO_MODEM) throw failure
                val crash = ModemCrashes.recent()
                if (crash == null && !restarted) throw failure
                if (left == 0) throw StudioError(failure.kind, crash?.reason ?: failure.detail, failure)
                Thread.sleep(4_000)
            }
        }
    }

    private fun look() {
        val backup = backups.newest()
        current.update { it.copy(backup = backup) }
        Chip.notQualcomm()?.let { throw StudioError(StudioError.Kind.NOT_QUALCOMM, it) }
        RootShell.require()
        val cards = try {
            PhoneCards.list()
        } catch (none: StudioError) {
            if (none.kind != StudioError.Kind.NO_CARD_FILES) throw none
            val legacy = PhoneCards.listLegacy()
            if (legacy.isEmpty()) throw none
            lookLegacy(legacy)
            return
        }
        val (scan, card) = ModemHelper.open(app).use { helper ->
            val bytes = helper.read(RfCardPhone.SCAN_PATH) ?: throw StudioError(StudioError.Kind.NO_CARD)
            val card = try {
                RfCardPhone.cardId(RfCardRffe.parseScan(bytes).card)
            } catch (odd: IllegalArgumentException) {
                throw StudioError(StudioError.Kind.NO_CARD, odd.message.orEmpty(), odd)
            }
            bytes to card
        }
        val path = cards[card] ?: throw StudioError(StudioError.Kind.CARD_FILE_MISSING, card)
        val dats = RfCardMbn.rfcardDats(PhoneCards.read(listOf(path)).getValue(path))
        fun stock(of: String) = dats.firstOrNull { it.path == of }?.efs ?: throw StudioError(StudioError.Kind.CARD_FILE_MISSING, of)
        val stockRes = stock(RfCardPhone.resPath(card))
        val stockCmn = stock(RfCardPhone.cmnPath(card))
        val (res, cmn) = ModemHelper.open(app).use { it.read(RfCardPhone.resPath(card)) to it.read(RfCardPhone.cmnPath(card)) }
        val subband = lookSubband(card, cards, cmn)
        // A sub-band cmn is this app's only while its calibration is in place; else it reads as not ours, to be removed.
        val knownCmn = if (subband?.inPlace == true && subband.active) cmn!! else stockCmn
        val phone = Phone(
            card, scan, stockRes, stockCmn, RfCardInspect.contents(stockRes),
            RfCardInspect.inPlace(res, cmn, stockRes, knownCmn), res, cmn, ModemRestart.refusal() == null, subband,
            builtInPack = compatiblePack(cards.keys, stockRes),
        )
        // The switch follows the phone: on while the cmn in place carries the sub-bands, off while they cannot be had.
        val subBands = when {
            subband?.active != true -> false
            subband.inPlace -> true
            else -> null
        }
        val channels = if (subband?.secondaryOnly == true) readChannels().let { UpperB28.channels(wantedChannels(it), it, saved.getBoolean(UPPER_MAIN, false)) } else null
        val chinaSim = ChinaPhone.newBandsOnly(PhoneHardware.model(), simOperators())
        // A test that broke off is asked about again: the build it was trying may be the one in place.
        val broken = brokenTest()
        current.update {
            it.copy(
                channels = channels, phone = phone, options = subBands?.let { on -> it.options.copy(subBands = on) } ?: it.options,
                chinaSim = chinaSim, held = heldOf(card),
                addBack = it.addBack ?: broken?.takeIf { _ -> it.step != Step.TESTING }?.let { test -> AddBack.Interrupted(test.plan.trials, test.plan.undecided.size) },
            )
        }
    }

    private fun readChannels(): Map<Int, ByteArray?> = ModemHelper.open(app).use { helper -> UpperB28.SLOTS.associateWith { helper.read(UpperB28.path(it)) } }

    /**
     * Puts the named channels in the lists of both SIM slots and reads them back; with [clear], or where they may be the
     * main carrier, takes them out. The modem reads them when it starts. Returns whether anything changed.
     */
    private fun putChannels(helper: ModemHelper, clear: Boolean = false): Boolean {
        val wanted = if (clear) emptyList() else current.value.channels?.listed ?: return false
        var changed = false
        for (slot in UpperB28.SLOTS) {
            val path = UpperB28.path(slot)
            val now = helper.read(path)
            val next = UpperB28.merge(now, wanted)
            if (now contentEquals next) continue
            if (next == null) helper.delete(path) else helper.write(path, next)
            if (!(helper.read(path) contentEquals next)) throw StudioError(StudioError.Kind.SUBBAND, "$path reads back different")
            changed = true
        }
        return changed
    }

    /** Built once per card: reading and trying every card takes a few seconds. */
    private var subbandSource: SubbandSource? = null
    private var subbandTried: String? = null

    /**
     * The first other card whose B28 / n28 split this card can take ([RfCardSubband.pickDonor]), fitted to China hardware,
     * which has no part for the upper half; null when none.
     */
    private fun subbandSource(card: String, cards: Map<String, String>): SubbandSource? {
        if (subbandTried == card) return subbandSource
        val files = PhoneCards.read(cards.values)
        val hardware = PhoneHardware.model()
        val found = RfCardSubband.pickDonor(card, cards.mapValues { files.getValue(it.value) })
            ?.let { if (PhoneHardware.china(hardware)) it.without28bPart(PhoneHardware.upperB28Port(hardware)) else it }
        subbandSource = found
        subbandTried = card
        return found
    }

    /** Null on a phone that is not OPLUS's and has no such NV backups; else whether the sub-bands can be had and where they stand. */
    private fun lookSubband(card: String, cards: Map<String, String>, cmn: ByteArray?): Subband? {
        val hardware = PhoneHardware.model()
        val verified = PhoneHardware.subbandVerifiedHere()
        if (PhoneHardware.project() == null && RootShell.run("[ -e /dev/block/bootdevice/by-name/oplusdycnvbk ]").code != 0) return null
        PhoneHardware.bar(RootShell.run(PhoneHardware.BAR_PROBE).out)?.let { bar ->
            // What is told of a module is only whether one is there, for it to be removed.
            val module = if (NvbkModule.unsupported() == null) runCatching { NvbkModule.status(app) { null } }.getOrNull() else null
            val source = runCatching { subbandSource(card, cards) }.getOrNull()
            return Subband(
                null, module, source?.donor, source?.cmn?.twins, source != null && carriesSubbands(cmn, source), verified, hardware,
                secondaryOnly = PhoneHardware.china(hardware), bar = bar,
            )
        }
        NvbkModule.unsupported()?.let { return Subband(it, null, null, null, false, verified, hardware) }
        val source = subbandSource(card, cards)
            ?: return Subband("no other card of this phone splits B28 and n28 in a way card $card can take", null, null, null, false, verified, hardware)
        val (module, limit) = if (PhoneHardware.actsUntried()) null to null else ModemHelper.open(app).use { helper ->
            NvbkModule.status(app) { item -> helper.read(NvbkModule.rfnvPath(item))?.let { OemNvbk.hex(OemNvbk.sha256(it)) } } to
                BandRange.limit(helper.read(BandRange.PATH))
        }
        return Subband(null, module, source.donor, source.cmn.twins, carriesSubbands(cmn, source), verified, hardware, limit, PhoneHardware.china(hardware))
    }

    /**
     * Whether [cmn] is a sub-band cmn of this card: it names the twins the calibration was built for, which the stock one
     * does not, whichever donor their settings came from. Taking the calibration away under such a cmn crashes the modem.
     */
    private fun carriesSubbands(cmn: ByteArray?, source: SubbandSource): Boolean {
        if (cmn == null || cmn.size < 6 || cmn[0] != 0x07.toByte()) return false
        return runCatching { RfCardSubband.twinsOf(RfCardZlib.decompress(cmn, 5)) == source.cmn.twins }.getOrDefault(false)
    }

    /** The scan names the card where it can; on SM8650 the helper may not reach the modem, so a failure only asks. */
    private fun lookLegacy(cards: Map<String, String>) {
        var problem: String? = null
        val hwid = try {
            ModemHelper.open(app).use { helper -> helper.read(RfCardPhone.SCAN_PATH)?.let { RfCardRffe.parseScan(it).card } }
        } catch (failure: Exception) {
            problem = failure.message ?: failure.javaClass.simpleName
            null
        }
        if (hwid == null && problem == null) problem = "${RfCardPhone.SCAN_PATH} is not there"
        val scanCard = hwid?.let(RfCardLegacy::defaultCard)?.takeIf { it in cards }
        if (hwid != null && scanCard == null) problem = "the RF scan names card $hwid; the phone has no ${RfCardLegacy.defaultCard(hwid)}.mbn"
        val kept = current.value.legacy?.base?.takeIf { it in cards }
        current.update { it.copy(phone = null, legacy = Legacy(cards, scanCard, problem, kept ?: scanCard)) }
    }

    fun pickLegacyBase(card: String) = current.update { s ->
        val legacy = s.legacy
        if (s.step != null || legacy == null || card !in legacy.cards) s else s.copy(legacy = Legacy(legacy.cards, legacy.scanCard, legacy.scanProblem, card))
    }

    fun showLegacy(build: RfCardLegacy.Build) = current.update { s ->
        if (s.step != null || s.legacy == null) s else s.copy(legacy = s.legacy.copy(shown = build, saved = null))
    }

    /** Reads every legacy card off the phone and tries each other one as donor of the phone's ([RfCardLegacy.choose]). */
    fun buildLegacy() {
        val legacy = current.value.legacy ?: return
        val base = legacy.base ?: return
        val lowerMimo = current.value.options.lowerMimo
        run(Step.BUILDING) {
            val files = PhoneCards.read(legacy.cards.values)
            val choice = RfCardLegacy.choose(base, legacy.cards.mapValues { files.getValue(it.value) }, lowerMimo)
            current.update { it.copy(legacy = it.legacy?.copy(choice = choice, shown = choice.merged ?: choice.best, saved = null)) }
        }
    }

    /**
     * Saves the shown build to the app's folder (Android/data/im.hiroki.rfcardstudio/files/legacy/BASE-TIME/): the
     * card under the name the modem asks for, and report.json. Nothing goes to the phone's firmware.
     */
    fun saveLegacy() {
        val build = current.value.legacy?.shown?.takeIf { it.accepted } ?: return
        run(Step.SAVING) {
            val root = app.getExternalFilesDir("legacy") ?: File(app.filesDir, "legacy")
            val dir = File(root, "${build.baseCard}-${System.currentTimeMillis() / 1000}").apply { mkdirs() }
            File(dir, "${build.baseCard}.mbn").writeBytes(build.output!!)
            File(dir, "report.json").writeText(legacyReport(build).toString(2) + "\n")
            current.update { it.copy(legacy = it.legacy?.copy(saved = dir.absolutePath)) }
        }
    }

    private fun legacyReport(build: RfCardLegacy.Build) = JSONObject().apply {
        put("base", build.baseCard)
        put("card", build.baseName)
        put("donors", JSONArray(build.donors))
        put("lower_mimo", current.value.options.lowerMimo)
        put("lte_ca_before", build.lteBefore)
        put("lte_ca_after", build.lteAfter)
        put("bg_info_before", build.bgBefore)
        put("bg_info_after", build.bgAfter)
        put("added_keys", JSONArray(build.addedKeys))
        put("skipped", JSONObject(build.rows.filter { it.status != RfCardLegacy.Status.ADDED }.groupingBy { it.status.name }.eachCount()))
        put("rejected_donors", JSONObject(build.rejectedDonors))
        put("output_sha256", build.outputSha256)
        put("output_size", build.output?.size)
        put("checks", JSONArray(build.checks.map { JSONObject().put("name", it.name).put("passed", it.passed).put("detail", it.detail) }))
        put("signature_regenerated", false)
        put("written_to_phone", false)
        put("tftp_path", "/readonly/firmware/image/modem_pr/so/${build.baseCard}.mbn")
    }

    fun change(options: Options) {
        if (current.getAndUpdate { if (it.step != null) it else it.copy(options = options, choice = null, preview = null) }.step == null) save(options)
    }

    fun pick(candidate: RfCardDonor.Candidate) {
        val phone = current.value.phone ?: return
        work.launch {
            val preview = preview(candidate, phone)
            current.update { if (it.step == null && it.choice != null) it.copy(preview = preview) else it }
        }
    }

    private fun preview(candidate: RfCardDonor.Candidate, phone: Phone): Preview? {
        val built = candidate.result.efsRes ?: return null
        val source = subbandSource?.takeIf { current.value.options.subBands && phone.subband?.active == true && it.card == phone.card }
        val res = source?.let { RfCardSubband.resEfs(built, it.donorResRaw, it.cmn) } ?: built
        val cmn = source?.cmn?.efs ?: phone.stockCmn
        fun sameDat(a: ByteArray?, b: ByteArray) = a != null && (a.contentEquals(b) ||
            runCatching { RfCardZlib.decompress(a, 5).contentEquals(RfCardZlib.decompress(b, 5)) }.getOrDefault(false))
        val same = phone.inPlace is RfCardInspect.InPlace.Modified && sameDat(phone.res, res) && sameDat(phone.cmn, cmn)
        return Preview(candidate, RfCardInspect.contents(res), same, res, cmn, source != null)
    }

    fun discard() = current.update { if (it.step != null) it else it.copy(choice = null, preview = null) }

    fun dismissNotice() = current.update { it.copy(notice = null) }

    fun build() {
        val phone = current.value.phone ?: return
        val options = current.value.options
        run(Step.BUILDING) {
            val paths = PhoneCards.list()
            val files = PhoneCards.read(paths.values)
            val cards = paths.mapValues { files.getValue(it.value) }
            val base = cards[phone.card] ?: throw StudioError(StudioError.Kind.CARD_FILE_MISSING, phone.card)
            val fiveGOnly = if (options.useBuiltInPack && (options.endc || options.nrca)) {
                compatiblePack(cards.keys, phone.stockRes)?.cards().orEmpty()
            } else emptyMap()
            // The SIM is read again: it may have been changed since the phone was looked at. With a China SIM in
            // China hardware, what the test of the built-in combos left out stays out.
            val chinaSim = ChinaPhone.newBandsOnly(PhoneHardware.model(), simOperators())
            current.update { it.copy(chinaSim = chinaSim) }
            val held = if (chinaSim && fiveGOnly.isNotEmpty()) heldOf(phone.card) else null
            val choice = RfCardDonor.choose(
                phone.card, base, cards, null, phone.scan, null, options.ulCa, options.lowerMimo, options.endc, options.nrca, fiveGOnly,
                fiveGNewBandsOnly = held != null, fiveGHeldBands = held?.let(FiveGAddBack::wholeBands),
            )
            val preview = (choice.merged ?: choice.best)?.let { preview(it, phone) }
            current.update { it.copy(choice = choice, preview = preview) }
        }
    }

    fun writeModified(backupFirst: Boolean) {
        val state = current.value
        val preview = state.preview ?: return
        lastWriteHadPack = preview.candidate.card == RfCardDonor.MERGED && state.phone?.builtInPack != null &&
            state.options.useBuiltInPack && (state.options.endc || state.options.nrca)
        write(preview.res, preview.cmn, preview.subBands, Notice.What.MODIFIED, backupFirst)
    }

    fun writeStock(backupFirst: Boolean) {
        val phone = current.value.phone ?: return
        write(phone.stockRes, phone.stockCmn, false, Notice.What.STOCK, backupFirst)
    }

    private fun write(res: ByteArray, cmn: ByteArray, subBands: Boolean, what: Notice.What, backupFirst: Boolean) {
        val phone = current.value.phone ?: return
        run(if (backupFirst) Step.BACKING_UP else Step.WRITING) {
            // Twin paths without calibration crash the modem as soon as it tunes them: look again right before.
            if (subBands) requireSubbands()
            if (backupFirst) {
                val backup = backups.make()
                current.update { it.copy(backup = backup) }
                at(Step.WRITING)
            }
            finish(phone, what, put(phone, res, cmn, subBands))
        }
    }

    private fun requireSubbands() {
        look()
        if (current.value.phone?.subband?.active != true) throw StudioError(StudioError.Kind.SUBBAND, "the calibration for the sub-band paths is not in place")
        requireChannels()
    }

    /** Writes the pair and reads it back ([RfCardOverride.write]); whether the flash confirmed it. */
    private fun put(phone: Phone, res: ByteArray, cmn: ByteArray, subBands: Boolean): Boolean = ModemHelper.open(app).use { helper ->
        if (subBands) putChannels(helper)
        try {
            override(helper).write(phone.card, res, cmn)
        } catch (failure: RfCardOverride.Failed) {
            runCatching { helper.commit() }
            throw StudioError(
                if (failure.leftovers.isEmpty()) StudioError.Kind.WRITE_UNDONE else StudioError.Kind.WRITE_LEFT,
                failure.leftovers.joinToString().ifEmpty { failure.cause?.message.orEmpty() }, failure,
            )
        }
        helper.commit()
    }

    /** On hardware that cannot transmit in B28's upper half, nothing opens it before a channel there is named. */
    private fun requireChannels() {
        val state = current.value
        if (state.phone?.subband?.secondaryOnly == true && state.channels?.wanted.isNullOrEmpty()) {
            throw StudioError(StudioError.Kind.SUBBAND, "no B28 channel is named to be kept as a secondary carrier only")
        }
    }

    /** Writes the named channels alone and restarts the modem, for a phone that has the calibration already. */
    fun writeChannels() {
        val phone = current.value.phone ?: return
        run(Step.WRITING) {
            look()
            requireChannels()
            val synced = ModemHelper.open(app).use { helper ->
                putChannels(helper)
                helper.commit()
            }
            finish(phone, Notice.What.CHANNELS, synced)
        }
    }

    /**
     * Lets the named channels be the main carrier ([on]: out of both slots' lists) or keeps them off again, and restarts
     * the modem. The choice is kept once the lists are written.
     */
    fun allowUpperMain(on: Boolean) {
        val phone = current.value.phone ?: return
        run(Step.WRITING) {
            look()
            requireChannels()
            current.update { it.copy(channels = it.channels?.copy(main = on)) }
            val synced = try {
                ModemHelper.open(app).use { helper ->
                    putChannels(helper)
                    helper.commit()
                }
            } catch (failure: Throwable) {
                look()
                throw failure
            }
            saved.edit().putBoolean(UPPER_MAIN, on).apply()
            finish(phone, Notice.What.CHANNELS, synced)
        }
    }

    fun remove() {
        val phone = current.value.phone ?: return
        run(Step.REMOVING) {
            val synced = ModemHelper.open(app).use { helper ->
                override(helper).remove(phone.card)
                helper.commit()
            }
            finish(phone, Notice.What.REMOVED, synced)
        }
    }

    fun restart() {
        val phone = current.value.phone ?: return
        if (!phone.restartsModem) return
        run(Step.RESTARTING) { finish(phone, Notice.What.RESTARTED, true) }
    }

    // The test of the built-in combos ([FiveGAddBack]).

    /** The last write was of a build with the built-in combos: a crash after it may be theirs. */
    private var lastWriteHadPack = false

    @Volatile
    private var addBackStop = false

    /** The test's files: its plan while it runs, its history, and what was in place before it. They outlast the app. */
    private val testFolder get() = java.io.File(app.filesDir, "addback").apply { mkdirs() }
    private fun testFile(name: String) = java.io.File(testFolder, name)

    /** What the last finished test left out on [card]; null while none has finished. */
    private fun heldOf(card: String): List<String>? = saved.getString("held_$card", null)?.split(' ')?.filter { it.isNotEmpty() }

    private fun servingOf(text: String): Map<Int, String> = text.lines().filter { '=' in it }
        .associate { it.substringBefore('=').toInt() to it.substringAfter('=') }

    /** A test that broke off: its plan and baseline as last kept. */
    private fun brokenTest(): FiveGAddBack.Saved? = runCatching {
        val plan = FiveGAddBack.Plan.parse(testFile("plan.txt").readText()) ?: return null
        FiveGAddBack.Saved(plan, servingOf(testFile("baseline.txt").readText()), testFile("steps.jsonl").readLines().count { it.isNotBlank() })
    }.getOrNull()

    /** Asks whether to run the test; from the settings. */
    fun askAddBack() = current.update { if (it.step == null && it.canAddBack && it.addBack == null) it.copy(addBack = AddBack.Offer(0)) else it }

    /** Closes what the test asks or tells; not while it runs. */
    fun dismissAddBack() = current.update { if (it.addBack is AddBack.Running) it else it.copy(addBack = null) }

    /** Stops the test after the trial it is at: what passed so far stays. */
    fun stopAddBack() {
        addBackStop = true
        current.update { state -> (state.addBack as? AddBack.Running)?.let { state.copy(addBack = it.copy(stopping = true)) } ?: state }
    }

    fun startAddBack() = addBack(resume = false, end = false)

    /** Goes on with a test that broke off. */
    fun resumeAddBack() = addBack(resume = true, end = false)

    /** Ends a test that broke off: the build of what had passed is written and watched. */
    fun endAddBack() = addBack(resume = true, end = true)

    private fun addBack(resume: Boolean, end: Boolean) {
        val state = current.value
        val phone = state.phone ?: return
        if (phone.builtInPack == null || !phone.restartsModem || !resume && !state.canAddBack) return
        addBackStop = false
        run(Step.TESTING) {
            current.update { it.copy(addBack = AddBack.Running(null)) }
            try {
                runAddBack(phone, if (resume) brokenTest() else null, end)
            } catch (failure: Exception) {
                // The build in place may be one that was being tried: the plan is kept, and the person is asked again.
                runCatching { look() }
                current.update { it.copy(addBack = brokenTest()?.let { test -> AddBack.Interrupted(test.plan.trials, test.plan.undecided.size) }) }
                throw failure
            }
        }
    }

    private fun sha256(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /**
     * [FiveGAddBack.run] on this phone. The builds are the merged one of the phone's own cards with the built-in
     * cards after them, as [build] makes it, with the switches as they are; each is written and read back as any
     * build is ([put]), and the modem is restarted and watched as after any write ([ModemRestart.run]), then for
     * [WATCH_MS] more: the crash of 2026-12-18 came up to half a minute after a restart.
     */
    private fun runAddBack(phone: Phone, broken: FiveGAddBack.Saved?, end: Boolean) {
        val options = current.value.options
        val paths = PhoneCards.list()
        val files = PhoneCards.read(paths.values)
        val cards = paths.mapValues { files.getValue(it.value) }
        val base = cards[phone.card] ?: throw StudioError(StudioError.Kind.CARD_FILE_MISSING, phone.card)
        val pack = compatiblePack(cards.keys, phone.stockRes) ?: throw IllegalStateException("the built-in combos do not fit this phone")
        val more = pack.cards().toSortedMap().map { it.key to it.value }
        // The donors in the order the merged build takes them; the built-in cards come after, as in RfCardDonor.choose.
        val donors = RfCardDonor.choose(phone.card, base, cards, null, phone.scan, null, options.ulCa, options.lowerMimo, options.endc, options.nrca)
            .ranked.filter { it.result.accepted }.map { it.card to cards.getValue(it.card) }
        check(donors.isNotEmpty()) { "no card of this phone can be a source" }
        val cache = RfCardGenerator.DonorCache()
        fun make(whole: Collection<String>?): RfCardGenerator.Result = RfCardGenerator.generate(
            base, donors, null, options.ulCa, options.lowerMimo, options.endc, cache, options.nrca, more,
            fiveGNewBandsOnly = whole != null, fiveGWholeBands = FiveGAddBack.wholeBands(whole.orEmpty()),
        ).also { check(it.accepted) { "the build was rejected: ${it.rejections.joinToString("; ")}" } }
        fun pair(result: RfCardGenerator.Result) = checkNotNull(preview(RfCardDonor.Candidate(RfCardDonor.MERGED, result, null, null), phone)) { "the build has no res" }
        val whole = make(null)
        val kept = make(emptyList())
        val groups = FiveGAddBack.groups(kept.raw!!, whole.raw!!)
        val names = groups.map { it.bands }
        // A test that broke off goes on only over the same groups: the switches or the cards may have changed since.
        val resumed = broken?.takeIf { it.plan.groups == names.toSet() }
        if (resumed == null) {
            // What was in place before the test is kept, to go back to. After a test that broke off, the pair in place
            // may be one it was trying: what that test kept as "before" still is.
            val before = setOf("before_res.bin", "before_cmn.bin")
            testFolder.listFiles()?.filter { broken == null || it.name !in before }?.forEach { it.delete() }
            if (broken == null) {
                phone.res?.let { testFile("before_res.bin").writeBytes(it) }
                phone.cmn?.let { testFile("before_cmn.bin").writeBytes(it) }
            }
            testFile("header.json").writeText(
                FiveGAddBack.Json.encode(
                    linkedMapOf(
                        "app" to linkedMapOf("version" to BuildConfig.VERSION_NAME, "commit" to BuildConfig.COMMIT, "source" to "https://github.com/jason5545/rfcard-studio"),
                        "phone" to linkedMapOf(
                            "manufacturer" to Build.MANUFACTURER, "hardware_model" to PhoneHardware.model(), "firmware_model" to Build.MODEL,
                            "device" to Build.DEVICE, "project" to PhoneHardware.project(), "firmware" to Build.DISPLAY, "android" to Build.VERSION.RELEASE,
                            "baseband" to Build.getRadioVersion().orEmpty(), "chip" to PhoneHardware.property("ro.soc.model"),
                        ),
                        "sim_operators" to simOperators(), "card" to phone.card,
                        "switches" to linkedMapOf(
                            "ul_ca" to options.ulCa, "lower_mimo" to options.lowerMimo, "endc" to options.endc, "nrca" to options.nrca,
                            "sub_bands" to pair(kept).subBands,
                        ),
                        "pack" to linkedMapOf("name" to pack.name, "cards" to pack.ids.size),
                        "donors" to donors.map { it.first },
                        "builds" to linkedMapOf(
                            "stock_res_sha256" to sha256(phone.stockRes),
                            "before_res_sha256" to testFile("before_res.bin").takeIf { it.isFile }?.readBytes()?.let(::sha256),
                            "whole_res_sha256" to sha256(pair(whole).res), "baseline_res_sha256" to sha256(pair(kept).res),
                        ),
                        "groups" to groups.map { linkedMapOf("bands" to it.bands, "endc" to it.endc, "nrca" to it.nrca, "names" to it.names) },
                        "limits" to linkedMapOf("trials" to FiveGAddBack.Plan.LIMIT, "alone" to FiveGAddBack.Plan.SOLO, "watch_seconds" to WATCH_MS / 1000),
                        "began" to java.time.Instant.now().toString(),
                    ),
                ),
            )
        }
        // What each SIM was registered on at the baseline, once there is one: a restart is watched until it is back.
        var known = resumed?.baseline
        val bench = object : FiveGAddBack.Bench {
            override fun write(groups: List<String>?): String {
                if (groups == null) {
                    val res = testFile("before_res.bin").takeIf { it.isFile }?.readBytes()
                    val cmn = testFile("before_cmn.bin").takeIf { it.isFile }?.readBytes()
                    if (res != null && cmn != null) {
                        put(phone, res, cmn, false)
                        return sha256(res)
                    }
                    ModemHelper.open(app).use { helper ->
                        override(helper).remove(phone.card)
                        helper.commit()
                    }
                    return ""
                }
                val made = pair(if (groups.isEmpty()) kept else make(groups))
                if (made.subBands) requireSubbands()
                put(phone, made.res, made.cmn, made.subBands)
                return sha256(made.res)
            }

            override fun watch(): FiveGAddBack.Seen {
                val began = System.nanoTime()
                fun seconds() = ((System.nanoTime() - began) / 1_000_000_000).toInt()
                val mark = ModemCrashes.read().lastOrNull()?.at ?: 0.0
                fun crashes() = ModemCrashes.ownAfter(ModemCrashes.read(), mark).map { it.reason }
                try {
                    ModemRestart.run(app)
                } catch (failure: StudioError) {
                    val seen = crashes()
                    return FiveGAddBack.Seen(seen, null, problem = if (seen.isEmpty()) "the modem could not be watched: ${failure.kind} ${failure.detail}".trim() else null, seconds = seconds())
                }
                val soon = System.nanoTime() + WATCH_MS * 1_000_000
                val late = System.nanoTime() + WATCH_LATE_MS * 1_000_000
                var now = Serving.read()
                while (true) {
                    val seen = crashes()
                    if (seen.isNotEmpty()) return FiveGAddBack.Seen(seen, now.serving.takeIf { it.isNotEmpty() }, now.carriers, seconds = seconds())
                    val settled = known?.let { FiveGAddBack.back(it, now.serving) } ?: FiveGAddBack.registered(now.serving)
                    if (System.nanoTime() >= late || settled && System.nanoTime() >= soon) break
                    Thread.sleep(3_000)
                    now = Serving.read()
                }
                return FiveGAddBack.Seen(emptyList(), now.serving.takeIf { it.isNotEmpty() }, now.carriers, seconds = seconds())
            }

            override fun stopAsked() = addBackStop
            override fun now() = System.currentTimeMillis()

            override fun keep(plan: String?, baseline: Map<Int, String>?, record: String) {
                // The record first: a plan ahead of its history would lose a step.
                testFile("steps.jsonl").appendText(record + "\n")
                baseline?.let { serving ->
                    known = serving
                    testFile("baseline.txt").writeText(serving.entries.joinToString("\n") { "${it.key}=${it.value}" })
                }
                plan?.let { testFile("plan.txt").writeText(it) }
            }

            override fun show(phase: FiveGAddBack.Phase, plan: FiveGAddBack.Plan?, step: FiveGAddBack.Step?) = current.update {
                it.copy(
                    addBack = AddBack.Running(
                        phase, (plan?.trials ?: 0) + 1, names.size, plan?.undecided?.size ?: names.size,
                        step?.groups?.size ?: 0, step?.alone == true, addBackStop,
                    ),
                )
            }
        }
        val outcome = FiveGAddBack.run(bench, names, resumed, end)
        val plan = outcome.plan
        // What did not pass stays out of every build with a China SIM from now on; without a baseline nothing is known.
        if (plan != null) saved.edit().putString("held_${phone.card}", (names - plan.kept.toSet()).joinToString(" ")).apply()
        testFile("plan.txt").delete()
        testFile("result.json").writeText(
            FiveGAddBack.Json.encode(
                linkedMapOf(
                    "reason" to outcome.reason, "verified" to outcome.verified,
                    "baseline" to outcome.baseline?.mapKeys { (slot, _) -> "sim${slot + 1}" },
                    "kept" to plan?.kept,
                    "out" to plan?.out?.map { linkedMapOf("group" to it.group, "cause" to it.cause.name, "with" to it.with, "alone" to it.alone?.name) },
                    "undecided" to plan?.undecided, "trials" to plan?.trials, "ended" to java.time.Instant.now().toString(),
                ),
            ),
        )
        runCatching { lookPatiently(restarted = true) }
        val report = saveTestReport()
        current.update {
            it.copy(
                choice = null, preview = null,
                addBack = AddBack.Finished(
                    outcome.reason, plan != null, names.size, plan?.kept?.size ?: 0, plan?.out.orEmpty(), plan?.undecided?.size ?: 0,
                    plan?.trials ?: 0, outcome.verified, report,
                ),
            )
        }
    }

    /**
     * The test's record as it stands, finished or not, as a zip in Download/RFCardStudio ([DiagnosticReport.save]):
     * report.txt for reading, experiment.json as data, a README that says how to read both, and the override in place.
     */
    private fun saveTestReport(): ReportDone = try {
        val state = current.value
        val steps = testFile("steps.jsonl").takeIf { it.isFile }?.readLines().orEmpty().filter { it.isNotBlank() }
        val header = testFile("header.json").takeIf { it.isFile }?.readText() ?: "null"
        val result = testFile("result.json").takeIf { it.isFile }?.readText() ?: "null"
        val text = buildString {
            append(reportText(state))
            appendLine()
            appendLine("Test of the built-in 5G combos (README.md says how to read it; experiment.json has it as data)")
            for (line in steps) {
                val step = runCatching { org.json.JSONObject(line) }.getOrNull() ?: continue
                appendLine("${step.optInt("number")}. ${step.optString("time")} ${step.optString("step")}: ${step.optString("verdict", "-")}, ${step.optString("basis")}")
                step.optJSONArray("batch")?.takeIf { it.length() > 0 }?.let { appendLine("    batch (${it.length()}): ${(0 until it.length()).joinToString(" ") { i -> it.getString(i) }}") }
                appendLine("    on top of ${step.optJSONArray("kept")?.length() ?: 0} kept; res sha256 ${step.optString("sha256")}")
                val restarts = step.optJSONArray("restarts") ?: continue
                for (i in 0 until restarts.length()) {
                    val seen = restarts.getJSONObject(i)
                    val crashes = seen.optJSONArray("crashes")
                    appendLine("    restart ${i + 1} (${seen.optInt("seconds")} s): ${crashes?.length() ?: 0} crashes by itself; serving ${seen.opt("serving")}; ${seen.optJSONArray("carriers")}" +
                        (if (seen.isNull("problem")) "" else "; ${seen.optString("problem")}"))
                    for (c in 0 until (crashes?.length() ?: 0)) appendLine("        ${crashes!!.getString(c)}")
                }
            }
            appendLine("Result: ${if (result == "null") "not ended" else result}")
        }
        val files = LinkedHashMap<String, ByteArray>()
        files["experiment.json"] = "{\"format\":1,\"header\":$header,\"steps\":[${steps.joinToString(",")}],\"result\":$result}".toByteArray()
        files["README.md"] = app.assets.open("addback-README.md").use { it.readBytes() }
        state.phone?.let { phone ->
            phone.res?.let { files[RfCardPhone.resPath(phone.card).substringAfterLast('/')] = it }
            phone.cmn?.let { files[RfCardPhone.cmnPath(phone.card).substringAfterLast('/')] = it }
        }
        ReportDone(DiagnosticReport.save(app, text, files))
    } catch (failure: Exception) {
        ReportDone(null, failure.message ?: failure.javaClass.simpleName)
    }

    /** Saves the record of a test that broke off, for sending as it is. */
    fun saveAddBackReport() {
        if (current.getAndUpdate { if (it.step != null) it else it.copy(step = Step.SAVING) }.step != null) return
        work.launch {
            val done = saveTestReport()
            current.update { state -> state.copy(step = null, addBack = (state.addBack as? AddBack.Interrupted)?.copy(report = done) ?: state.addBack) }
        }
    }

    /** What the last restart came to, for a report made after its notice is closed. */
    private var lastRestart = ""

    /** Restarts the modem where the kernel restarts it alone, then reads the state again. */
    private fun finish(phone: Phone, what: Notice.What, synced: Boolean) {
        current.update { it.copy(restartDue = true) }
        var crashes = emptyList<String>()
        if (phone.restartsModem) {
            at(Step.RESTARTING)
            val began = System.currentTimeMillis()
            crashes = try {
                ModemRestart.run(app)
            } catch (failure: StudioError) {
                lastRestart = "${DiagnosticReport.time(began)} $what: ${failure.kind} ${failure.detail}"
                throw failure
            }
            lastRestart = "${DiagnosticReport.time(began)} $what: the modem crashed by itself ${crashes.size} times, then stayed up" +
                crashes.joinToString("") { "\n    $it" }
            current.update { it.copy(restartDue = false) }
        }
        at(Step.CHECKING)
        lookPatiently(restarted = phone.restartsModem)
        // A build with the built-in combos that the modem crashed on: the test that finds which of them is offered.
        val offer = what == Notice.What.MODIFIED && crashes.isNotEmpty() && lastWriteHadPack
        current.update {
            it.copy(
                choice = null, preview = null, notice = Notice.Done(what, phone.restartsModem, synced, crashes),
                addBack = if (offer && it.canAddBack && it.addBack == null) AddBack.Offer(crashes.size) else it.addBack,
            )
        }
    }

    /**
     * Saves [DiagnosticReport] and leaves the notice shown as it is: it is asked for from there. Reads the kernel's log,
     * OPLUS's record and telephony's state; of the modem, only what was read before, since it may not be answering.
     */
    fun saveReport() {
        if (current.getAndUpdate { if (it.step != null) it else it.copy(step = Step.SAVING, report = null) }.step != null) return
        work.launch {
            val done = try {
                val state = current.value
                val files = LinkedHashMap<String, ByteArray>()
                state.phone?.let { phone ->
                    phone.res?.let { files[RfCardPhone.resPath(phone.card).substringAfterLast('/')] = it }
                    phone.cmn?.let { files[RfCardPhone.cmnPath(phone.card).substringAfterLast('/')] = it }
                }
                ReportDone(DiagnosticReport.save(app, reportText(state), files))
            } catch (failure: Exception) {
                ReportDone(null, failure.message ?: failure.javaClass.simpleName)
            }
            current.update { it.copy(step = null, report = done) }
        }
    }

    private fun reportText(state: UiState): String = buildString {
        fun sha(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        fun counts(c: RfCardInspect.Counts) = "LTE CA ${c.lte}, EN-DC ${c.endc}, NR-CA ${c.nrca}"
        val now = System.currentTimeMillis()
        appendLine("RFCard Studio ${BuildConfig.VERSION_NAME} (${BuildConfig.COMMIT}) report, ${DiagnosticReport.time(now)}")
        appendLine("No IMEI, phone number or cell identity is in this file or beside it.")
        appendLine()
        appendLine("Phone: ${Build.MANUFACTURER} ${PhoneHardware.model()} (firmware model ${Build.MODEL}, device ${Build.DEVICE}, project ${PhoneHardware.project() ?: "?"})")
        appendLine("Firmware: ${Build.DISPLAY}, Android ${Build.VERSION.RELEASE}")
        appendLine("Baseband: ${Build.getRadioVersion().orEmpty()}")
        appendLine("Chip: ${PhoneHardware.property("ro.soc.model") ?: "?"}")
        val phone = state.phone
        if (phone == null) {
            appendLine("Card: not read" + (state.legacy?.let { " (SM8650 cards, base ${it.base})" } ?: ""))
        } else {
            appendLine("Card: ${phone.card}, as shipped ${counts(phone.stock.counts)}")
            val inPlace = when (val p = phone.inPlace) {
                is RfCardInspect.InPlace.Modified -> "modified, ${counts(p.contents.counts)}"
                else -> p.toString()
            }
            appendLine("Override in place: $inPlace")
            phone.res?.let { appendLine("  res ${it.size} bytes, sha256 ${sha(it)}") }
            phone.cmn?.let { appendLine("  cmn ${it.size} bytes, sha256 ${sha(it)}${if (it.contentEquals(phone.stockCmn)) " (the card's own)" else ""}") }
            appendLine("Modem restarts alone: ${phone.restartsModem}; a restart is due: ${state.restartDue}")
            appendLine("Built-in 5G combos fit this phone: ${phone.builtInPack != null}; China hardware with a China SIM: ${state.chinaSim}; left out by the test of them: ${state.held?.joinToString(" ")?.ifEmpty { "none" } ?: "not tested"}")
            phone.subband?.let { appendLine("Sub-bands: module ${it.module?.state ?: "none"}, in place ${it.inPlace}, source ${it.donor ?: "none"}, unsupported ${it.unsupported ?: "no"}") }
        }
        appendLine("Switches: ${state.options}")
        state.channels?.let { appendLine("Upper B28 channels: wanted ${it.wanted}, as main carrier ${it.main}") }
        appendLine()
        appendLine("Last restart by this app: ${lastRestart.ifEmpty { "none since the app was opened" }}")
        when (val notice = state.notice) {
            is Notice.Failed -> appendLine("Notice shown: failed, ${notice.kind} ${notice.detail}")
            is Notice.Done -> appendLine("Notice shown: ${notice.what}, synced ${notice.synced}, crashes ${notice.crashes.size}")
            null -> {}
        }
        appendLine()
        appendLine("Kernel log, crashed processors (its clock now: ${DiagnosticReport.uptime()} s):")
        DiagnosticReport.kernelLines().ifEmpty { listOf("none") }.forEach { appendLine("  $it") }
        appendLine()
        appendLine("OPLUS record of modem crashes, the last forty:")
        DiagnosticReport.history().takeLast(40).let { rows ->
            if (rows.isEmpty()) appendLine("  none, or not kept on this firmware")
            rows.forEach { appendLine("  ${DiagnosticReport.time(it.at)}  ${it.reason}") }
        }
        appendLine()
        appendLine("Networks (SIM operators ${PhoneHardware.property("gsm.sim.operator.numeric") ?: "?"}, registered on ${PhoneHardware.property("gsm.operator.numeric") ?: "?"}, ${PhoneHardware.property("gsm.network.type") ?: "?"}):")
        DiagnosticReport.radio().ifEmpty { listOf("not read") }.forEach { appendLine("  $it") }
    }

    /**
     * [SubbandCheck] on this phone: reads the cards, the NV backups and EFS's calibration files, and builds the twins'
     * calibration in memory. Writes nothing. Returns the report and the two images it was built from.
     */
    private fun inspectSubbands(phone: Phone): Triple<SubbandCheck.Report, ByteArray?, ByteArray?> {
        val cards = PhoneCards.list()
        val files = PhoneCards.read(cards.values)
        val about = linkedMapOf(
            "model" to Build.MODEL,
            "brand" to Build.BRAND,
            "market_name" to PhoneHardware.property("ro.vendor.oplus.market.name"),
            "project" to PhoneHardware.project(),
            "hardware" to PhoneHardware.model(),
            "soc" to PhoneHardware.property("ro.soc.model"),
            "build" to PhoneHardware.property("ro.build.display.id"),
            "app" to BuildConfig.VERSION_NAME,
        )
        val (dynamic, static) = NvbkModule.images(app)
        val report = ModemHelper.open(app).use { helper ->
            SubbandCheck.inspect(
                SubbandCheck.Inputs(
                    about, phone.card, cards.mapValues { files.getValue(it.value) }, ksud = RootShell.run("[ -x /data/adb/ksud ]").code == 0,
                    dynamic = dynamic, static = static, efs = { item -> helper.read(NvbkModule.rfnvPath(item)) },
                    bandRange = helper.read(BandRange.PATH),
                ),
            )
        }
        return Triple(report, dynamic?.bytes, static?.bytes)
    }

    /** The report as JSON in the app's folder (Android/data/im.hiroki.rfcardstudio/files/subband-check/). */
    private fun saveCheck(report: SubbandCheck.Report, card: String) {
        val json = JSONObject(report.data).toString(1)
        val root = app.getExternalFilesDir("subband-check") ?: File(app.filesDir, "subband-check")
        val file = File(root.apply { mkdirs() }, "${PhoneHardware.model()}-$card-${System.currentTimeMillis() / 1000}.json")
        file.writeText(json + "\n")
        current.update { it.copy(subbandCheck = SubbandCheckDone(report, json, file.absolutePath)) }
    }

    /** The compatibility check alone: one tap, one report to send back. */
    fun checkSubbands() {
        val phone = current.value.phone ?: return
        run(Step.INSPECTING) { saveCheck(inspectSubbands(phone).first, phone.card) }
    }

    /**
     * Builds the sub-band twins' calibration from the phone's own NV backups and installs the module that serves it
     * ([NvbkModule]), only when every condition of [SubbandCheck] is met; it acts once the phone restarts. Nothing is
     * written to the modem here, and the sub-bands themselves wait until the modem is seen to hold the calibration.
     */
    fun prepareSubbands() {
        val phone = current.value.phone ?: return
        run(Step.PREPARING) {
            fun refuse(why: String): Nothing = throw StudioError(StudioError.Kind.SUBBAND, why)
            phone.subband?.bar?.let { refuse("root is not there while the phone starts ($it)") }
            val (report, dynamic, static) = inspectSubbands(phone)
            val plan = report.plan
            val source = report.source
            if (plan == null || source == null || dynamic == null) {
                saveCheck(report, phone.card)
                refuse(report.blockers.joinToString("\n").ifEmpty { report.verdict.name })
            }
            // Before the module, which takes the limit on B28 away when the phone restarts.
            requireChannels()
            if (phone.subband?.secondaryOnly == true) ModemHelper.open(app).use { helper -> if (putChannels(helper)) helper.commit() }
            try {
                NvbkModule.install(app, NvbkModule.zip(app, dynamic, static, plan, source.donor, source.cmn.twins))
            } catch (refused: IllegalStateException) {
                refuse(refused.message.orEmpty())
            }
            current.update { it.copy(rebootDue = true) }
            look()
            current.update { it.copy(notice = Notice.Done(Notice.What.SUBBAND_INSTALLED, false, true)) }
        }
    }

    /** Marks the calibration module for removal, once the pair in place no longer carries the sub-bands. */
    fun removeSubbands() {
        val phone = current.value.phone ?: return
        run(Step.REMOVING) {
            look()
            if (current.value.phone?.subband?.inPlace == true || phone.subband?.inPlace == true) {
                throw StudioError(StudioError.Kind.SUBBAND, "write the pair without the sub-bands first: twin paths without calibration crash the modem")
            }
            try {
                NvbkModule.uninstall()
            } catch (refused: IllegalStateException) {
                throw StudioError(StudioError.Kind.SUBBAND, refused.message.orEmpty(), refused)
            }
            // The limit on B28 comes back with the same restart, so the list is not needed after it.
            if (phone.subband?.secondaryOnly == true) ModemHelper.open(app).use { helper -> if (putChannels(helper, clear = true)) helper.commit() }
            current.update { it.copy(rebootDue = true) }
            look()
            current.update { it.copy(notice = Notice.Done(Notice.What.SUBBAND_REMOVED, false, true)) }
        }
    }

    /** Restarts the phone, for the calibration module to act. */
    fun rebootPhone() {
        if (current.value.step != null) return
        work.launch { NvbkModule.reboot() }
    }

    private fun override(helper: ModemHelper) = RfCardOverride(object : RfCardOverride.Files {
        override fun write(path: String, content: ByteArray) = helper.write(path, content)
        override fun read(path: String, max: Int): ByteArray? = helper.read(path)
        override fun remove(path: String) = helper.delete(path)
    })

    private companion object {
        /** Saved: the upper B28 channels may be the main carrier ([UpperB28.Channels.main]). */
        const val UPPER_MAIN = "upper_main"
        val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
