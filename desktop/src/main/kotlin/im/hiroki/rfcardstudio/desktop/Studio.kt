package im.hiroki.rfcardstudio.desktop

import im.hiroki.rfcardstudio.diag.Adb
import im.hiroki.rfcardstudio.diag.AdbProblem
import im.hiroki.rfcardstudio.diag.Connection
import im.hiroki.rfcardstudio.diag.DiagNoAnswer
import im.hiroki.rfcardstudio.diag.DiagRefused
import im.hiroki.rfcardstudio.diag.Efs
import im.hiroki.rfcardstudio.diag.EfsError
import im.hiroki.rfcardstudio.diag.NoDiagPort
import im.hiroki.rfcardstudio.diag.SerialLink
import im.hiroki.rfcardstudio.diag.UsbLink
import im.hiroki.rfcardstudio.diag.EfsOpener
import im.hiroki.rfcardstudio.rfcard.FiveGPack
import im.hiroki.rfcardstudio.rfcard.RfCardDonor
import im.hiroki.rfcardstudio.rfcard.RfCardGenerator
import im.hiroki.rfcardstudio.rfcard.RfCardInspect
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
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.prefs.Preferences

/** What is being done now; one thing at a time. */
enum class Step { CHECKING, BUILDING, WRITING, REMOVING, SAVING, FTM_ENTERING, FTM_OPENING, FTM_LEAVING }

/**
 * Factory test mode, asked for from here ([Studio.enterFtm]). ASKED: the restart was sent, and only the person at the
 * phone can tell whether it came up in that mode. ON: it did, and its DIAG port is open; it stays there until it is
 * restarted ([Studio.leaveFtm]).
 */
enum class Ftm { ASKED, ON }

/** How the modem is reached: a DIAG port the phone shows by itself, or a rooted phone through adb. */
enum class Way { USB, ADB }

/** Where the phone's RF card files come from: read off a rooted phone, or a folder of its firmware's. */
enum class CardsFrom { PHONE, FOLDER }

/** What the build takes besides every LTE CA combo of the phone's other cards (the Android app's switches). */
data class Options(
    val ulCa: Boolean = RfCardGenerator.DEFAULT_UL_CA,
    val lowerMimo: Boolean = RfCardGenerator.DEFAULT_LOWER_MIMO,
    val endc: Boolean = RfCardGenerator.DEFAULT_ENDC,
    val nrca: Boolean = RfCardGenerator.DEFAULT_NRCA,
    /** Add EN-DC and NR-CA combos from the pack that comes with the app; the merged build only. */
    val useBuiltInPack: Boolean = false,
)

data class Settings(
    val way: Way = Way.USB,
    /** The DIAG port for [Way.USB]: "auto", "vid:pid[:interface]", a serial port, "tcp:host:port". */
    val port: String = "auto",
    val cardsFrom: CardsFrom = CardsFrom.FOLDER,
    val folder: String = "",
    val options: Options = Options(),
    /** "" follows the system; "en" or "zh-Hant". */
    val language: String = "",
) {
    /** Reading the cards off the phone takes root, which only adb gives. */
    val cardsSource: CardsFrom get() = if (way == Way.ADB) cardsFrom else CardsFrom.FOLDER
}

/** What can go wrong, as the window names it. */
enum class Problem {
    NO_PORT, NO_ADB, NO_PHONE, SEVERAL_PHONES, UNAUTHORIZED, NO_ROOT, NO_DIAG_TOOL, NO_ANSWER, REFUSED, NO_CARD, NO_FOLDER,
    NO_CARD_FILES, CARD_FILE_MISSING, WRITE_UNDONE, WRITE_LEFT, OTHER,

    /** In factory test mode adb does not see the phone, so nothing can be asked of it from here. */
    FTM_NO_PHONE,

    /** In factory test mode the phone would not show its DIAG interface, or the computer cannot open it. */
    FTM_NO_DIAG,
}

class StudioError(val problem: Problem, val detail: String = "", cause: Throwable? = null) :
    Exception(if (detail.isEmpty()) problem.name else "${problem.name}: $detail", cause)

/** The phone's RF card files and what they say of the card in use. */
class Cards(
    /** Card id → MBN, the version the modem uses where a card comes in several. */
    val files: Map<String, ByteArray>,
    val stockRes: ByteArray,
    val stockCmn: ByteArray,
    val stock: RfCardInspect.Contents,
    val inPlace: RfCardInspect.InPlace,
    val builtInPack: FiveGPack?,
    /**
     * The pair in place splits B28 / n28 into sub-bands, which the card's own cmn does not: the Android app wrote it,
     * with the calibration its KernelSU module serves. This program builds no such pair; it only reads one.
     */
    val subBands: Boolean = false,
)

/** The card the modem uses and what its file system holds for it; [cards] null while the card files are not found. */
class Phone(
    val card: String,
    val scan: ByteArray,
    val res: ByteArray?,
    val cmn: ByteArray?,
    val cards: Cards?,
    /** Why there are no [cards]. */
    val cardsProblem: StudioError? = null,
)

/** A build picked to look at, not written yet. */
class Preview(
    val candidate: RfCardDonor.Candidate,
    val contents: RfCardInspect.Contents,
    /** It is what the phone has already. */
    val same: Boolean,
    val res: ByteArray,
    val cmn: ByteArray,
)

sealed interface Notice {
    /** Written or removed; it takes effect when the phone restarts. [synced] false: the modem did not confirm the flash write. */
    class Done(val what: What, val synced: Boolean, val backup: String?) : Notice
    class Saved(val folder: String) : Notice
    class Failed(val problem: Problem, val detail: String) : Notice

    /** The phone restarted as usual: its firmware does not enter factory test mode from adb. */
    data object FtmClosed : Notice

    /** The phone was sent out of factory test mode, restarting. */
    data object FtmLeft : Notice
    enum class What { MODIFIED, STOCK, REMOVED }
}

data class UiState(
    val step: Step? = null,
    val settings: Settings = Settings(),
    val phone: Phone? = null,
    val choice: RfCardDonor.Choice? = null,
    val preview: Preview? = null,
    val notice: Notice? = null,
    /** A change the modem has not read yet: it reads the files when the phone starts. */
    val restartDue: Boolean = false,
    val ftm: Ftm? = null,
)

/**
 * The desktop app's state and what it does: the Android app's StudioViewModel with the modem at the other end of a
 * cable. It never restarts anything; a change is read when the phone restarts.
 */
class Studio(
    private val store: Preferences = Preferences.userRoot().node("im/hiroki/rfcardstudio/desktop"),
    private val modem: EfsOpener = EfsOpener.REAL,
    private val data: File = dataFolder(),
    /** adb, or null where there is none. */
    private val adb: () -> Adb? = { Adb.find()?.let { Adb(it) } },
    /** Whether a DIAG port can be opened right now. */
    private val diagPort: () -> Boolean = { UsbLink.ports().isNotEmpty() || SerialLink.likely().isNotEmpty() },
    private val settleMs: Long = 1_500,
) {
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val current = MutableStateFlow(UiState(settings = saved()))

    val state: StateFlow<UiState> get() = current

    private val pack by lazy {
        FiveGPack.parse(checkNotNull(javaClass.getResourceAsStream("/${FiveGPack.ASSET}")) { "the built-in pack is missing" }.use { it.readBytes() }.decodeToString())
    }

    private fun saved(): Settings {
        val d = Settings()
        val o = d.options
        return Settings(
            way = runCatching { Way.valueOf(store.get("way", d.way.name)) }.getOrDefault(d.way),
            port = store.get("port", d.port),
            cardsFrom = runCatching { CardsFrom.valueOf(store.get("cards_from", d.cardsFrom.name)) }.getOrDefault(d.cardsFrom),
            folder = store.get("folder", d.folder),
            options = Options(
                store.getBoolean("ul_ca", o.ulCa), store.getBoolean("lower_mimo", o.lowerMimo), store.getBoolean("endc", o.endc),
                store.getBoolean("nrca", o.nrca), store.getBoolean("more_cards", o.useBuiltInPack),
            ),
            language = store.get("language", d.language),
        )
    }

    private fun save(settings: Settings) {
        store.put("way", settings.way.name)
        store.put("port", settings.port)
        store.put("cards_from", settings.cardsFrom.name)
        store.put("folder", settings.folder)
        store.putBoolean("ul_ca", settings.options.ulCa)
        store.putBoolean("lower_mimo", settings.options.lowerMimo)
        store.putBoolean("endc", settings.options.endc)
        store.putBoolean("nrca", settings.options.nrca)
        store.putBoolean("more_cards", settings.options.useBuiltInPack)
        store.put("language", settings.language)
        runCatching { store.flush() }
    }

    /** Changes the settings. A build made with other switches goes; the phone is read again only when asked. */
    fun change(settings: Settings) {
        val before = current.getAndUpdate {
            when {
                it.step != null -> it
                it.settings.options == settings.options -> it.copy(settings = settings)
                else -> it.copy(settings = settings, choice = null, preview = null)
            }
        }
        if (before.step == null) save(settings)
    }

    fun dismissNotice() = current.update { it.copy(notice = null) }

    fun discard() = current.update { if (it.step != null) it else it.copy(choice = null, preview = null) }

    private fun run(step: Step, block: () -> Unit) {
        if (current.getAndUpdate { if (it.step != null) it else it.copy(step = step, notice = null) }.step != null) return
        work.launch {
            try {
                block()
            } catch (failure: Throwable) {
                val error = errorOf(failure)
                current.update { it.copy(notice = Notice.Failed(error.problem, error.detail)) }
            } finally {
                current.update { it.copy(step = null) }
            }
        }
    }

    private fun connection(settings: Settings): Connection = when (settings.way) {
        Way.USB -> Connection.Port(settings.port.ifBlank { "auto" })
        Way.ADB -> Connection.AdbRoot(Adb.find() ?: throw StudioError(Problem.NO_ADB))
    }

    /** Reads the phone: the card in use, what is in place for it, and the card files. */
    fun check() = run(Step.CHECKING) { look() }

    private fun look() {
        val settings = current.value.settings
        current.update { it.copy(phone = null, choice = null, preview = null) }
        val (scan, pair) = modem.use(connection(settings)) { efs ->
            val scan = efs.read(RfCardPhone.SCAN_PATH) ?: throw StudioError(Problem.NO_CARD, "${RfCardPhone.SCAN_PATH} is not there")
            val card = cardOf(scan)
            scan to (efs.read(RfCardPhone.resPath(card)) to efs.read(RfCardPhone.cmnPath(card)))
        }
        val card = cardOf(scan)
        val (res, cmn) = pair
        val cards = try {
            cards(settings, card, res, cmn) to null
        } catch (failure: Throwable) {
            null to errorOf(failure)
        }
        current.update { it.copy(phone = Phone(card, scan, res, cmn, cards.first, cards.second)) }
    }

    private fun cardOf(scan: ByteArray): String = try {
        RfCardPhone.cardId(RfCardRffe.parseScan(scan).card)
    } catch (odd: IllegalArgumentException) {
        throw StudioError(Problem.NO_CARD, odd.message.orEmpty(), odd)
    }

    private fun cards(settings: Settings, card: String, res: ByteArray?, cmn: ByteArray?): Cards {
        val read: Map<String, ByteArray> = when (settings.cardsSource) {
            CardsFrom.PHONE -> Adb(Adb.find() ?: throw StudioError(Problem.NO_ADB)).cards()
            CardsFrom.FOLDER -> cardFiles(settings.folder)
        }
        val files = RfCardPhone.pick(read).mapValues { read.getValue(it.value) }
        val base = files[card] ?: throw StudioError(Problem.CARD_FILE_MISSING, card)
        val dats = try {
            RfCardMbn.rfcardDats(base)
        } catch (odd: RuntimeException) {
            throw StudioError(Problem.CARD_FILE_MISSING, "$card: ${odd.message}", odd)
        }
        fun stock(path: String) = dats.firstOrNull { it.path == path }?.efs ?: throw StudioError(Problem.CARD_FILE_MISSING, path)
        val stockRes = stock(RfCardPhone.resPath(card))
        val stockCmn = stock(RfCardPhone.cmnPath(card))
        val fits = runCatching { pack.takeIf { it.fits(files.keys, RfCardZlib.decompress(stockRes, 5)) } }.getOrNull()
        val subBands = cmn != null && !cmn.contentEquals(stockCmn) && runCatching {
            RfCardSubband.twinsOf(RfCardZlib.decompress(cmn, 5)).isNotEmpty() && RfCardSubband.twinsOf(RfCardZlib.decompress(stockCmn, 5)).isEmpty()
        }.getOrDefault(false)
        val inPlace = RfCardInspect.inPlace(res, cmn, stockRes, if (subBands) cmn!! else stockCmn)
        return Cards(files, stockRes, stockCmn, RfCardInspect.contents(stockRes), inPlace, fits, subBands)
    }

    /** Tries every other card as a source for the phone's ([RfCardDonor.choose]) and shows the best build. */
    fun build() {
        val phone = current.value.phone ?: return
        val cards = phone.cards ?: return
        val options = current.value.settings.options
        run(Step.BUILDING) {
            val base = cards.files.getValue(phone.card)
            val fiveGOnly = if (options.useBuiltInPack && (options.endc || options.nrca)) cards.builtInPack?.cards().orEmpty() else emptyMap()
            val choice = RfCardDonor.choose(
                phone.card, base, cards.files, null, phone.scan, null, options.ulCa, options.lowerMimo, options.endc, options.nrca, fiveGOnly,
            )
            val preview = (choice.merged ?: choice.best)?.let { preview(it, phone, cards) }
            current.update { it.copy(choice = choice, preview = preview) }
        }
    }

    fun pick(candidate: RfCardDonor.Candidate) {
        val phone = current.value.phone ?: return
        val cards = phone.cards ?: return
        current.update { if (it.step == null && it.choice != null) it.copy(preview = preview(candidate, phone, cards)) else it }
    }

    private fun preview(candidate: RfCardDonor.Candidate, phone: Phone, cards: Cards): Preview? {
        val res = candidate.result.efsRes ?: return null
        val cmn = cards.stockCmn
        fun sameDat(a: ByteArray?, b: ByteArray) = a != null && (a.contentEquals(b) ||
            runCatching { RfCardZlib.decompress(a, 5).contentEquals(RfCardZlib.decompress(b, 5)) }.getOrDefault(false))
        val same = cards.inPlace is RfCardInspect.InPlace.Modified && sameDat(phone.res, res) && sameDat(phone.cmn, cmn)
        return Preview(candidate, RfCardInspect.contents(res), same, res, cmn)
    }

    fun writeModified() {
        val preview = current.value.preview ?: return
        write(preview.res, preview.cmn, Notice.What.MODIFIED)
    }

    /** The card's own pair as an override: nothing changes, it only shows that this phone reads overrides. */
    fun writeStock() {
        val cards = current.value.phone?.cards ?: return
        write(cards.stockRes, cards.stockCmn, Notice.What.STOCK)
    }

    private fun write(res: ByteArray, cmn: ByteArray, what: Notice.What) {
        val phone = current.value.phone ?: return
        val settings = current.value.settings
        run(Step.WRITING) {
            val (synced, backup) = modem.use(connection(settings)) { efs ->
                val backup = keep(efs, phone.card)
                try {
                    RfCardOverride(efs.overrideFiles()).write(phone.card, res, cmn)
                } catch (failure: RfCardOverride.Failed) {
                    runCatching { efs.sync() }
                    current.update { it.copy(restartDue = true) }
                    throw StudioError(
                        if (failure.leftovers.isEmpty()) Problem.WRITE_UNDONE else Problem.WRITE_LEFT,
                        failure.leftovers.joinToString().ifEmpty { failure.cause?.message.orEmpty() }, failure,
                    )
                }
                efs.sync() to backup
            }
            finish(what, synced, backup)
        }
    }

    fun remove() {
        val phone = current.value.phone ?: return
        val settings = current.value.settings
        run(Step.REMOVING) {
            val (synced, backup) = modem.use(connection(settings)) { efs ->
                val backup = keep(efs, phone.card)
                RfCardOverride(efs.overrideFiles()).remove(phone.card)
                efs.sync() to backup
            }
            finish(Notice.What.REMOVED, synced, backup)
        }
    }

    /** Copies the pair in place to this computer before it is replaced or removed; the folder, or null when there was none. */
    private fun keep(efs: Efs, card: String): String? {
        val pair = listOf(RfCardPhone.resPath(card), RfCardPhone.cmnPath(card)).mapNotNull { path -> efs.read(path)?.let { path to it } }
        if (pair.isEmpty()) return null
        val folder = File(data, "replaced/$card-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())).apply { mkdirs() }
        pair.forEach { (path, bytes) -> File(folder, path.substringAfterLast('/')).writeBytes(bytes) }
        return folder.absolutePath
    }

    private fun finish(what: Notice.What, synced: Boolean, backup: String?) {
        current.update { it.copy(restartDue = true, step = Step.CHECKING) }
        look()
        current.update { it.copy(notice = Notice.Done(what, synced, backup)) }
    }

    /**
     * Sends the phone adb sees into factory test mode: `adb reboot ftm`. What comes of it shows on the phone alone (a
     * dark screen with a line of Chinese, or Android as always), so the window asks next ([ftmScreenSeen], [ftmNormalBoot]).
     */
    fun enterFtm() = run(Step.FTM_ENTERING) {
        val adb = adb() ?: throw StudioError(Problem.NO_ADB)
        adb.phone()
        adb.rebootFtm()
        current.update { it.copy(ftm = Ftm.ASKED, phone = null, choice = null, preview = null) }
    }

    /** The phone shows the test mode's screen: has it put its DIAG interface on USB, and reads it through that. */
    fun ftmScreenSeen() = run(Step.FTM_OPENING) {
        val adb = adb() ?: throw StudioError(Problem.NO_ADB)
        if (!adb.waitForPhone()) throw StudioError(Problem.FTM_NO_PHONE)
        if (!adb.enableDiag()) throw StudioError(Problem.FTM_NO_DIAG, "the phone did not take the USB setting")
        var there = false
        for (attempt in 0 until 10) {
            there = diagPort()
            if (there) break
            Thread.sleep(settleMs)
        }
        if (!there) throw StudioError(Problem.FTM_NO_DIAG, "the USB setting changed, but no DIAG port can be opened")
        val settings = current.value.settings.copy(way = Way.USB, port = "auto")
        save(settings)
        current.update { it.copy(settings = settings, ftm = Ftm.ON) }
        look()
    }

    /** The phone came up as always: this firmware does not do it. */
    fun ftmNormalBoot() = current.update { if (it.step != null) it else it.copy(ftm = null, notice = Notice.FtmClosed) }

    /** Restarts the phone out of factory test mode. A change written there is read as it starts. */
    fun leaveFtm() = run(Step.FTM_LEAVING) {
        val adb = adb() ?: throw StudioError(Problem.NO_ADB)
        if (!adb.waitForPhone(3)) throw StudioError(Problem.FTM_NO_PHONE)
        adb.reboot()
        current.update { it.copy(ftm = null, phone = null, choice = null, preview = null, restartDue = false, notice = Notice.FtmLeft) }
    }

    /** Saves the shown build's pair, as it goes to `/rfc/`, to [folder]: for another tool to write. */
    fun export(folder: File) {
        val phone = current.value.phone ?: return
        val preview = current.value.preview ?: return
        run(Step.SAVING) {
            folder.mkdirs()
            File(folder, RfCardPhone.resPath(phone.card).substringAfterLast('/')).writeBytes(preview.res)
            File(folder, RfCardPhone.cmnPath(phone.card).substringAfterLast('/')).writeBytes(preview.cmn)
            current.update { it.copy(notice = Notice.Saved(folder.absolutePath)) }
        }
    }

    companion object {
        /** Where this app keeps what it replaced on a phone. */
        fun dataFolder(): File {
            val home = System.getProperty("user.home").orEmpty()
            val os = System.getProperty("os.name").orEmpty()
            return when {
                os.startsWith("Mac") -> File(home, "Library/Application Support/RFCard Studio")
                os.startsWith("Windows") -> File(System.getenv("APPDATA") ?: "$home/AppData/Roaming", "RFCard Studio")
                else -> File(System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() } ?: "$home/.local/share", "rfcard-studio")
            }
        }

        /**
         * The RF card files below [folder]: path → bytes. An unpacked modem image works as it is, the cards are searched
         * for (tools/verify-cards.sh does the same).
         */
        internal fun cardFiles(folder: String): Map<String, ByteArray> {
            if (folder.isBlank()) throw StudioError(Problem.NO_FOLDER)
            val root = File(folder)
            if (!root.isDirectory) throw StudioError(Problem.NO_FOLDER, folder)
            val found = root.walkTopDown().maxDepth(12).filter { it.isFile && RfCardPhone.cardOf(it.name) != null }.toList()
            if (found.isEmpty()) throw StudioError(Problem.NO_CARD_FILES, folder)
            // The same file name in two folders (an image unpacked twice): the first wins, as on the phone.
            return found.sortedBy { it.path }.distinctBy { it.name }.associate { it.path to it.readBytes() }
        }

        internal fun errorOf(failure: Throwable): StudioError = when (failure) {
            is StudioError -> failure
            is NoDiagPort -> StudioError(Problem.NO_PORT, failure.message.orEmpty(), failure)
            is DiagNoAnswer -> StudioError(Problem.NO_ANSWER, failure.message.orEmpty(), failure)
            is DiagRefused -> StudioError(Problem.REFUSED, failure.message.orEmpty(), failure)
            is EfsError -> StudioError(Problem.REFUSED, failure.message.orEmpty(), failure)
            is AdbProblem -> StudioError(
                when (failure.kind) {
                    AdbProblem.Kind.NO_ADB -> Problem.NO_ADB
                    AdbProblem.Kind.NO_PHONE -> Problem.NO_PHONE
                    AdbProblem.Kind.SEVERAL_PHONES -> Problem.SEVERAL_PHONES
                    AdbProblem.Kind.UNAUTHORIZED -> Problem.UNAUTHORIZED
                    AdbProblem.Kind.NO_ROOT -> Problem.NO_ROOT
                    AdbProblem.Kind.NO_DIAG_TOOL -> Problem.NO_DIAG_TOOL
                    AdbProblem.Kind.NO_CARD_FILES -> Problem.NO_CARD_FILES
                    AdbProblem.Kind.FAILED -> Problem.OTHER
                },
                failure.detail, failure,
            )
            else -> StudioError(Problem.OTHER, failure.message ?: failure.javaClass.simpleName, failure)
        }
    }
}
