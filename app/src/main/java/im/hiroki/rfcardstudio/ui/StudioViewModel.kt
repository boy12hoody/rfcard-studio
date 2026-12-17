package im.hiroki.rfcardstudio.ui

import android.app.Application
import android.os.Build
import im.hiroki.rfcardstudio.BuildConfig
import androidx.lifecycle.AndroidViewModel
import im.hiroki.rfcardstudio.modem.Chip
import im.hiroki.rfcardstudio.modem.ModemHelper
import im.hiroki.rfcardstudio.modem.ModemRestart
import im.hiroki.rfcardstudio.modem.PartitionBackups
import im.hiroki.rfcardstudio.modem.PhoneHardware
import im.hiroki.rfcardstudio.modem.StudioError
import im.hiroki.rfcardstudio.modem.RootShell
import im.hiroki.rfcardstudio.nvbk.NvbkModule
import im.hiroki.rfcardstudio.nvbk.OemNvbk
import im.hiroki.rfcardstudio.nvbk.SubbandCal
import im.hiroki.rfcardstudio.nvbk.SubbandCheck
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
     * module is not installed, and only the read-only check ([StudioViewModel.checkSubbands]) is offered.
     */
    val verified: Boolean = true,
    /** The hardware model ([PhoneHardware.model]). */
    val hardware: String? = null,
) {
    val active get() = verified && unsupported == null && module?.state == NvbkModule.State.ACTIVE
}

/** A read-only sub-band check ([SubbandCheck]) and where its report was saved. */
class SubbandCheckDone(val report: SubbandCheck.Report, val path: String)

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
)

sealed interface Notice {
    /** Done; [restarted] false: it takes effect once the phone restarts. [synced] false: flash not confirmed. */
    class Done(val what: What, val restarted: Boolean, val synced: Boolean) : Notice
    class Failed(val kind: StudioError.Kind?, val detail: String) : Notice
    enum class What { MODIFIED, STOCK, REMOVED, RESTARTED, SUBBAND_INSTALLED, SUBBAND_REMOVED }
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
)

class StudioViewModel(private val app: Application) : AndroidViewModel(app) {
    private val backups = PartitionBackups(app)
    /** The switches as last set, so the app opens with them: a build is compared to the phone's with them. */
    private val saved = app.getSharedPreferences("options", android.content.Context.MODE_PRIVATE)
    private val current = MutableStateFlow(UiState(step = null, options = savedOptions()))

    private fun savedOptions() = Options().let { d ->
        Options(
            ulCa = saved.getBoolean("ul_ca", d.ulCa),
            lowerMimo = saved.getBoolean("lower_mimo", d.lowerMimo),
            endc = saved.getBoolean("endc", d.endc),
            nrca = saved.getBoolean("nrca", d.nrca),
            subBands = saved.getBoolean("sub_bands", d.subBands),
        )
    }

    private fun save(options: Options) = saved.edit()
        .putBoolean("ul_ca", options.ulCa)
        .putBoolean("lower_mimo", options.lowerMimo)
        .putBoolean("endc", options.endc)
        .putBoolean("nrca", options.nrca)
        .putBoolean("sub_bands", options.subBands)
        .apply()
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

    fun check() = run(Step.CHECKING) { look() }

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
        current.update { it.copy(phone = phone, options = subBands?.let { on -> it.options.copy(subBands = on) } ?: it.options) }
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

    /** Null on a phone without OPLUS NV backups; else whether the sub-bands can be had and where they stand. */
    private fun lookSubband(card: String, cards: Map<String, String>, cmn: ByteArray?): Subband? {
        val hardware = PhoneHardware.model()
        if (!PhoneHardware.subbandVerifiedHere()) return Subband(null, null, null, null, false, verified = false, hardware = hardware)
        if (RootShell.run("[ -e /dev/block/bootdevice/by-name/oplusdycnvbk ]").code != 0) return null
        NvbkModule.unsupported()?.let { return Subband(it, null, null, null, false) }
        val source = subbandSource(card, cards)
            ?: return Subband("no other card of this phone splits B28 and n28 in a way card $card can take", null, null, null, false)
        val module = ModemHelper.open(app).use { helper ->
            NvbkModule.status { item -> helper.read(NvbkModule.rfnvPath(item))?.let { OemNvbk.hex(OemNvbk.sha256(it)) } }
        }
        return Subband(null, module, source.donor, source.cmn.twins, carriesSubbands(cmn, source))
    }

    /**
     * Whether [cmn] is the sub-band cmn, compared decompressed: the phone's zlib and the one that wrote the file may
     * compress the same bytes differently (the Python tools' file differs from this app's build of the same cmn).
     */
    private fun carriesSubbands(cmn: ByteArray?, source: SubbandSource): Boolean {
        if (cmn == null || cmn.size < 6 || cmn[0] != 0x07.toByte()) return false
        return runCatching { RfCardZlib.decompress(cmn, 5).contentEquals(source.cmn.raw) }.getOrDefault(false)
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
            val choice = RfCardDonor.choose(phone.card, base, cards, null, phone.scan, null, options.ulCa, options.lowerMimo, options.endc, options.nrca)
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
            }
            if (backupFirst) {
                val backup = backups.make()
                current.update { it.copy(backup = backup) }
                at(Step.WRITING)
            }
            val synced = ModemHelper.open(app).use { helper ->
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
        if (phone.restartsModem) {
            at(Step.RESTARTING)
            ModemRestart.run(app)
            current.update { it.copy(restartDue = false) }
        }
        at(Step.CHECKING)
        look()
        current.update { it.copy(choice = null, preview = null, notice = Notice.Done(what, phone.restartsModem, synced)) }
    }

    /**
     * Builds the sub-band twins' calibration from the phone's own NV backups and installs the module that serves it
     * ([NvbkModule]); it acts once the phone restarts. Nothing is written to the modem here.
     */
    fun prepareSubbands() {
        val phone = current.value.phone ?: return
        run(Step.PREPARING) {
            fun refuse(why: String): Nothing = throw StudioError(StudioError.Kind.SUBBAND, why)
            if (!PhoneHardware.subbandVerifiedHere()) refuse("not tried on ${PhoneHardware.model()} hardware; run the read-only check instead")
            NvbkModule.unsupported()?.let { refuse(it) }
            val source = subbandSource(phone.card, RfCardPhone.list()) ?: refuse("no other card of this phone splits B28 and n28 in a way card ${phone.card} can take")
            try {
                val bases = NvbkModule.bases(app)
                val rfid = bases.static?.let { static ->
                    val candidates = OemNvbk.rfids(static).distinct().flatMap { SubbandCal.staticItems(static, bases.dynamic, it).keys }.distinct()
                    val efs = ModemHelper.open(app).use { helper ->
                        candidates.mapNotNull { item -> helper.read(NvbkModule.rfnvPath(item))?.let { item to it } }.toMap()
                    }
                    SubbandCal.staticRfid(static, bases.dynamic, efs)
                        // With the module running, EFS holds the variant's files with the twins added.
                        ?: SubbandCal.staticRfid(static, bases.dynamic, efs, source.cmn.twins)
                        ?: refuse("the calibration in EFS is none of the static backup's variants ${OemNvbk.rfids(static).distinct()}")
                }
                val plan = SubbandCal.plan(bases.dynamic, bases.static, rfid, source.cmn.twins)
                NvbkModule.install(app, NvbkModule.zip(app, bases, plan, source.donor, source.cmn.twins))
            } catch (refused: IllegalArgumentException) {
                refuse(refused.message.orEmpty())
            } catch (refused: IllegalStateException) {
                refuse(refused.message.orEmpty())
            }
            current.update { it.copy(rebootDue = true) }
            look()
            current.update { it.copy(notice = Notice.Done(Notice.What.SUBBAND_INSTALLED, false, true)) }
        }
    }

    /**
     * The read-only sub-band check: reads the cards, the NV backups and EFS's calibration files, builds the twins'
     * calibration in memory, and saves the report to the app's folder
     * (Android/data/im.hiroki.rfcardstudio/files/subband-check/). Nothing is written to the phone.
     */
    fun checkSubbands() {
        val phone = current.value.phone ?: return
        run(Step.INSPECTING) {
            val cards = RfCardPhone.list()
            val files = RfCardPhone.read(cards.values)
            val device = listOf(
                "model" to Build.MODEL,
                "brand" to Build.BRAND,
                "market name" to PhoneHardware.property("ro.vendor.oplus.market.name"),
                "project" to PhoneHardware.project(),
                "hardware" to PhoneHardware.model(),
                "SoC" to PhoneHardware.property("ro.soc.model"),
                "build" to PhoneHardware.property("ro.build.display.id"),
                "app" to BuildConfig.VERSION_NAME,
            )
            val (dynamic, static) = NvbkModule.images(app)
            val report = ModemHelper.open(app).use { helper ->
                SubbandCheck.inspect(
                    SubbandCheck.Inputs(
                        device, phone.card, cards.mapValues { files.getValue(it.value) },
                        ksud = RootShell.run("[ -x /data/adb/ksud ]").code == 0,
                        lsm = RootShell.run("cat /sys/kernel/security/lsm 2>/dev/null").out.trim().ifEmpty { null },
                        links = RootShell.run("ls -l /dev/block/bootdevice/by-name/ 2>/dev/null | grep -i nvbk").out,
                        dynamic = dynamic, static = static,
                        efs = { item -> helper.read(NvbkModule.rfnvPath(item)) },
                    ),
                )
            }
            val root = app.getExternalFilesDir("subband-check") ?: File(app.filesDir, "subband-check")
            val file = File(root.apply { mkdirs() }, "${PhoneHardware.model()}-${phone.card}-${System.currentTimeMillis() / 1000}.txt")
            file.writeText(report.text)
            current.update { it.copy(subbandCheck = SubbandCheckDone(report, file.absolutePath)) }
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
        val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
