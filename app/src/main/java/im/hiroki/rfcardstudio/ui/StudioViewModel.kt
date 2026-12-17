package im.hiroki.rfcardstudio.ui

import android.app.Application
import android.os.Build
import im.hiroki.rfcardstudio.BuildConfig
import androidx.lifecycle.AndroidViewModel
import im.hiroki.rfcardstudio.modem.Chip
import im.hiroki.rfcardstudio.modem.ModemCrashes
import im.hiroki.rfcardstudio.modem.ModemHelper
import im.hiroki.rfcardstudio.modem.ModemRestart
import im.hiroki.rfcardstudio.modem.PartitionBackups
import im.hiroki.rfcardstudio.modem.PhoneHardware
import im.hiroki.rfcardstudio.modem.StudioError
import im.hiroki.rfcardstudio.modem.RootShell
import im.hiroki.rfcardstudio.nvbk.BandRange
import im.hiroki.rfcardstudio.nvbk.NvbkModule
import im.hiroki.rfcardstudio.nvbk.OemNvbk
import im.hiroki.rfcardstudio.nvbk.SubbandCheck
import im.hiroki.rfcardstudio.nvbk.UpperB28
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
enum class Step { CHECKING, BUILDING, BACKING_UP, WRITING, REMOVING, RESTARTING, SAVING, PREPARING, INSPECTING }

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
) {
    val active get() = unsupported == null && module?.state == NvbkModule.State.ACTIVE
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
    /**
     * Take EN-DC and NR-CA combos from the cards of another phone as well ([MoreCards]), in the merged build only; LTE CA still comes from the phone's own cards alone ([RfCardDonor.choose]).
     */
    val moreCards: Boolean = false,
)

/** Cards from elsewhere for EN-DC and NR-CA ([Options.moreCards]): the app's own ([FiveGPack]) and those in its folder. */
data class MoreCards(
    val dir: String,
    /** The phone the app's own are from, and how many; 0 where they are of no use ([FiveGPack.fits]). */
    val builtInName: String = "",
    val builtIn: Int = 0,
    /** Card ids found in the folder, in order; one the app has too is taken from the folder. */
    val cards: List<String> = emptyList(),
    /** Files there that are left out: the name is not an RF card's, or the phone has a card of that id. */
    val ignored: List<String> = emptyList(),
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
    val moreCards: MoreCards? = null,
    /** The upper B28 channels; null where [Subband.secondaryOnly] does not hold. */
    val channels: UpperB28.Channels? = null,
)

class StudioViewModel(private val app: Application) : AndroidViewModel(app) {
    private val backups = PartitionBackups(app)
    /** The switches as last set, so the app opens with them: a build is compared to the phone's with them. */
    private val saved = app.getSharedPreferences("options", android.content.Context.MODE_PRIVATE)
    private val current = MutableStateFlow(UiState(step = null, options = savedOptions()))

    /**
     * The channels typed in, else those in the modem, else what is known for the SIMs' countries. The operator
     * properties are empty while the modem restarts, so what was found once is kept.
     */
    private fun wantedChannels(files: Map<Int, ByteArray?>): List<Int> {
        saved.getString(CHANNELS, null)?.let(UpperB28::parse)?.let { return it }
        val found = (UpperB28.channels(emptyList(), files).inPlace.values.flatten() + UpperB28.known(PhoneHardware.property("gsm.sim.operator.numeric"))).distinct().sorted()
        return found.ifEmpty { current.value.channels?.wanted.orEmpty() }
    }

    /** Keeps [channels] as the ones to stay off. Written with [writeChannels], or with a pair that has the sub-bands. */
    fun nameChannels(channels: List<Int>) {
        if (current.value.step != null) return
        saved.edit().putString(CHANNELS, UpperB28.text(channels)).apply()
        current.update { it.copy(channels = it.channels?.copy(wanted = channels)) }
    }

    private fun savedOptions() = Options().let { d ->
        Options(
            ulCa = saved.getBoolean("ul_ca", d.ulCa),
            lowerMimo = saved.getBoolean("lower_mimo", d.lowerMimo),
            endc = saved.getBoolean("endc", d.endc),
            nrca = saved.getBoolean("nrca", d.nrca),
            subBands = saved.getBoolean("sub_bands", d.subBands),
            moreCards = saved.getBoolean("more_cards", d.moreCards),
        )
    }

    private fun save(options: Options) = saved.edit()
        .putBoolean("ul_ca", options.ulCa)
        .putBoolean("lower_mimo", options.lowerMimo)
        .putBoolean("endc", options.endc)
        .putBoolean("nrca", options.nrca)
        .putBoolean("sub_bands", options.subBands)
        .putBoolean("more_cards", options.moreCards)
        .apply()

    /** The app's folder for cards from elsewhere (Android/data/im.hiroki.rfcardstudio/files/more-cards/). */
    private fun moreCardsDir(): File = app.getExternalFilesDir("more-cards") ?: File(app.filesDir, "more-cards").apply { mkdirs() }

    /**
     * The cards in [moreCardsDir], card id → file, by id, and whether the app's own go with them. A card whose id the
     * phone has is left out: the id names it in the build, and the phone's own card of that id is the one to use.
     * [stockRes] is the phone's own card, in the EFS layout.
     */
    private fun findMoreCards(phoneCards: Set<String>, stockRes: ByteArray): Pair<MoreCards, Map<String, File>> {
        val builtIn = if (pack.fits(phoneCards, RfCardZlib.decompress(stockRes, 5))) pack.ids.size else 0
        val dir = moreCardsDir()
        val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
        val found = java.util.TreeMap<String, File>()
        val ignored = ArrayList<String>()
        for (file in files) {
            val card = RfCardPhone.cardOf(file.name)
            if (card == null || card in phoneCards || card in found) ignored += file.name else found[card] = file
        }
        return MoreCards(dir.absolutePath, pack.name, builtIn, found.keys.toList(), ignored) to found
    }

    /** Another phone's EN-DC and NR-CA combos, which come with the app. */
    private val pack by lazy { FiveGPack.parse(app.assets.open(FiveGPack.ASSET).use { it.readBytes() }.decodeToString()) }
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
            RfCardPhone.list()
        } catch (none: StudioError) {
            if (none.kind != StudioError.Kind.NO_CARD_FILES) throw none
            val legacy = RfCardPhone.listLegacy()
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
        val dats = RfCardMbn.rfcardDats(RfCardPhone.read(listOf(path)).getValue(path))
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
        )
        // The switch follows the phone: on while the cmn in place carries the sub-bands, off while they cannot be had.
        val subBands = when {
            subband?.active != true -> false
            subband.inPlace -> true
            else -> null
        }
        val more = findMoreCards(cards.keys, stockRes).first
        val channels = if (subband?.secondaryOnly == true) readChannels().let { UpperB28.channels(wantedChannels(it), it) } else null
        current.update {
            it.copy(channels = channels, phone = phone, options = subBands?.let { on -> it.options.copy(subBands = on) } ?: it.options, moreCards = more)
        }
    }

    private fun readChannels(): Map<Int, ByteArray?> = ModemHelper.open(app).use { helper -> UpperB28.SLOTS.associateWith { helper.read(UpperB28.path(it)) } }

    /**
     * Puts the named channels in the lists of both SIM slots and reads them back; with [clear] takes them out. The modem reads them when it starts. Returns whether anything changed.
     */
    private fun putChannels(helper: ModemHelper, clear: Boolean = false): Boolean {
        val wanted = if (clear) emptyList() else current.value.channels?.wanted ?: return false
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

    /** The first other card whose B28 / n28 split this card can take ([RfCardSubband.pickDonor]); null when none. */
    private fun subbandSource(card: String, cards: Map<String, String>): SubbandSource? {
        if (subbandTried == card) return subbandSource
        val files = RfCardPhone.read(cards.values)
        val found = RfCardSubband.pickDonor(card, cards.mapValues { files.getValue(it.value) })
        subbandSource = found
        subbandTried = card
        return found
    }

    /** Null on a phone that is not OPLUS's and has no such NV backups; else whether the sub-bands can be had and where they stand. */
    private fun lookSubband(card: String, cards: Map<String, String>, cmn: ByteArray?): Subband? {
        val hardware = PhoneHardware.model()
        val verified = PhoneHardware.subbandVerifiedHere()
        if (PhoneHardware.project() == null && RootShell.run("[ -e /dev/block/bootdevice/by-name/oplusdycnvbk ]").code != 0) return null
        NvbkModule.unsupported()?.let { return Subband(it, null, null, null, false, verified, hardware) }
        val source = subbandSource(card, cards)
            ?: return Subband("no other card of this phone splits B28 and n28 in a way card $card can take", null, null, null, false, verified, hardware)
        val (module, limit) = if (PhoneHardware.actsUntried()) null to null else ModemHelper.open(app).use { helper ->
            NvbkModule.status { item -> helper.read(NvbkModule.rfnvPath(item))?.let { OemNvbk.hex(OemNvbk.sha256(it)) } } to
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
            val files = RfCardPhone.read(legacy.cards.values)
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
            val paths = RfCardPhone.list()
            val files = RfCardPhone.read(paths.values)
            val cards = paths.mapValues { files.getValue(it.value) }
            val base = cards[phone.card] ?: throw StudioError(StudioError.Kind.CARD_FILE_MISSING, phone.card)
            val (more, moreFiles) = findMoreCards(cards.keys, phone.stockRes)
            current.update { it.copy(moreCards = more) }
            val fiveGOnly = if (options.moreCards && (options.endc || options.nrca)) {
                (if (more.builtIn > 0) pack.cards() else emptyMap()) + moreFiles.mapValues { it.value.readBytes() }
            } else emptyMap()
            val choice = RfCardDonor.choose(
                phone.card, base, cards, null, phone.scan, null, options.ulCa, options.lowerMimo, options.endc, options.nrca, fiveGOnly,
            )
            val preview = (choice.merged ?: choice.best)?.let { preview(it, phone) }
            current.update { it.copy(choice = choice, preview = preview) }
        }
    }

    fun writeModified(backupFirst: Boolean) {
        val preview = current.value.preview ?: return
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
            if (subBands) {
                look()
                if (current.value.phone?.subband?.active != true) throw StudioError(StudioError.Kind.SUBBAND, "the calibration for the sub-band paths is not in place")
                requireChannels()
            }
            if (backupFirst) {
                val backup = backups.make()
                current.update { it.copy(backup = backup) }
                at(Step.WRITING)
            }
            val synced = ModemHelper.open(app).use { helper ->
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
            finish(phone, what, synced)
        }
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
            val synced = ModemHelper.open(app).use { helper ->
                putChannels(helper)
                helper.commit()
            }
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

    /** Restarts the modem where the kernel restarts it alone, then reads the state again. */
    private fun finish(phone: Phone, what: Notice.What, synced: Boolean) {
        current.update { it.copy(restartDue = true) }
        var crashes = emptyList<String>()
        if (phone.restartsModem) {
            at(Step.RESTARTING)
            crashes = ModemRestart.run(app)
            current.update { it.copy(restartDue = false) }
        }
        at(Step.CHECKING)
        lookPatiently(restarted = phone.restartsModem)
        current.update { it.copy(choice = null, preview = null, notice = Notice.Done(what, phone.restartsModem, synced, crashes)) }
    }

    /**
     * [SubbandCheck] on this phone: reads the cards, the NV backups and EFS's calibration files, and builds the twins'
     * calibration in memory. Writes nothing. Returns the report and the two images it was built from.
     */
    private fun inspectSubbands(phone: Phone): Triple<SubbandCheck.Report, ByteArray?, ByteArray?> {
        val cards = RfCardPhone.list()
        val files = RfCardPhone.read(cards.values)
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
        /** The preference with the upper B28 channels typed in. */
        const val CHANNELS = "upper_b28"
        val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
