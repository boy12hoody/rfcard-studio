package im.hiroki.rfcardstudio.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import im.hiroki.rfcardstudio.modem.Chip
import im.hiroki.rfcardstudio.modem.ModemHelper
import im.hiroki.rfcardstudio.modem.ModemRestart
import im.hiroki.rfcardstudio.modem.PartitionBackups
import im.hiroki.rfcardstudio.modem.StudioError
import im.hiroki.rfcardstudio.modem.RootShell
import im.hiroki.rfcardstudio.rfcard.RfCardDonor
import im.hiroki.rfcardstudio.rfcard.RfCardGenerator
import im.hiroki.rfcardstudio.rfcard.RfCardInspect
import im.hiroki.rfcardstudio.rfcard.RfCardMbn
import im.hiroki.rfcardstudio.rfcard.RfCardOverride
import im.hiroki.rfcardstudio.rfcard.RfCardPhone
import im.hiroki.rfcardstudio.rfcard.RfCardRffe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What is being done now; one thing at a time. */
enum class Step { CHECKING, BUILDING, BACKING_UP, WRITING, REMOVING, RESTARTING }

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
    /** Whether the kernel restarts the modem alone; else the phone has to be restarted. */
    val restartsModem: Boolean,
)

/** A build picked to look at, not written yet. */
class Preview(
    val candidate: RfCardDonor.Candidate,
    val contents: RfCardInspect.Contents,
    /** It is what the phone has already. */
    val same: Boolean,
)

data class Options(
    val targets: String = RfCardGenerator.DEFAULT_TARGETS.joinToString(", "),
    val ulCa: Boolean = RfCardGenerator.DEFAULT_UL_CA,
    val lowerMimo: Boolean = RfCardGenerator.DEFAULT_LOWER_MIMO,
    val endc: Boolean = RfCardGenerator.DEFAULT_ENDC,
)

sealed interface Notice {
    /** Done; [restarted] false: it takes effect once the phone restarts. [synced] false: flash not confirmed. */
    class Done(val what: What, val restarted: Boolean, val synced: Boolean) : Notice
    class Failed(val kind: StudioError.Kind?, val detail: String) : Notice
    enum class What { MODIFIED, STOCK, REMOVED, RESTARTED }
}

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
)

class StudioViewModel(private val app: Application) : AndroidViewModel(app) {
    private val backups = PartitionBackups(app)
    private val current = MutableStateFlow(UiState(step = null))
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
        val (scan, card) = ModemHelper.open(app).use { helper ->
            val bytes = helper.read(RfCardPhone.SCAN_PATH) ?: throw StudioError(StudioError.Kind.NO_CARD)
            val card = try {
                RfCardPhone.cardId(RfCardRffe.parseScan(bytes).card)
            } catch (odd: IllegalArgumentException) {
                throw StudioError(StudioError.Kind.NO_CARD, odd.message.orEmpty(), odd)
            }
            bytes to card
        }
        val path = RfCardPhone.list()[card] ?: throw StudioError(StudioError.Kind.CARD_FILE_MISSING, card)
        val dats = RfCardMbn.rfcardDats(RfCardPhone.read(listOf(path)).getValue(path))
        fun stock(of: String) = dats.firstOrNull { it.path == of }?.efs ?: throw StudioError(StudioError.Kind.CARD_FILE_MISSING, of)
        val stockRes = stock(RfCardPhone.resPath(card))
        val stockCmn = stock(RfCardPhone.cmnPath(card))
        val (res, cmn) = ModemHelper.open(app).use { it.read(RfCardPhone.resPath(card)) to it.read(RfCardPhone.cmnPath(card)) }
        val phone = Phone(
            card, scan, stockRes, stockCmn, RfCardInspect.contents(stockRes),
            RfCardInspect.inPlace(res, cmn, stockRes, stockCmn), res, ModemRestart.refusal() == null,
        )
        current.update { it.copy(phone = phone) }
    }

    fun change(options: Options) = current.update { if (it.step != null) it else it.copy(options = options, choice = null, preview = null) }

    fun pick(candidate: RfCardDonor.Candidate) {
        val phone = current.value.phone ?: return
        work.launch {
            val preview = preview(candidate, phone)
            current.update { if (it.step == null && it.choice != null) it.copy(preview = preview) else it }
        }
    }

    private fun preview(candidate: RfCardDonor.Candidate, phone: Phone): Preview? {
        val res = candidate.result.efsRes ?: return null
        return Preview(candidate, RfCardInspect.contents(res), phone.inPlace is RfCardInspect.InPlace.Modified && phone.res?.contentEquals(res) == true)
    }

    fun discard() = current.update { if (it.step != null) it else it.copy(choice = null, preview = null) }

    fun dismissNotice() = current.update { it.copy(notice = null) }

    fun build() {
        val phone = current.value.phone ?: return
        val options = current.value.options
        val (targets, wrong) = RfCardGenerator.parseTargets(options.targets)
        if (targets.isEmpty() || wrong.isNotEmpty()) return
        run(Step.BUILDING) {
            val paths = RfCardPhone.list()
            val files = RfCardPhone.read(paths.values)
            val cards = paths.mapValues { files.getValue(it.value) }
            val base = cards[phone.card] ?: throw StudioError(StudioError.Kind.CARD_FILE_MISSING, phone.card)
            val choice = RfCardDonor.choose(phone.card, base, cards, targets, phone.scan, null, options.ulCa, options.lowerMimo, options.endc)
            val preview = (choice.merged ?: choice.best)?.let { preview(it, phone) }
            current.update { it.copy(choice = choice, preview = preview) }
        }
    }

    fun writeModified(backupFirst: Boolean) {
        val res = current.value.preview?.candidate?.result?.efsRes ?: return
        write(res, Notice.What.MODIFIED, backupFirst)
    }

    fun writeStock(backupFirst: Boolean) {
        val res = current.value.phone?.stockRes ?: return
        write(res, Notice.What.STOCK, backupFirst)
    }

    private fun write(res: ByteArray, what: Notice.What, backupFirst: Boolean) {
        val phone = current.value.phone ?: return
        run(if (backupFirst) Step.BACKING_UP else Step.WRITING) {
            if (backupFirst) {
                val backup = backups.make()
                current.update { it.copy(backup = backup) }
                at(Step.WRITING)
            }
            val synced = ModemHelper.open(app).use { helper ->
                try {
                    override(helper).write(phone.card, res, phone.stockCmn)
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

    private fun override(helper: ModemHelper) = RfCardOverride(object : RfCardOverride.Files {
        override fun write(path: String, content: ByteArray) = helper.write(path, content)
        override fun read(path: String, max: Int): ByteArray? = helper.read(path)
        override fun remove(path: String) = helper.delete(path)
    })

    private companion object {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
