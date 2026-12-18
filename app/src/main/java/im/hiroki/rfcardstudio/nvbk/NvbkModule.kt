package im.hiroki.rfcardstudio.nvbk

import android.content.Context
import im.hiroki.rfcardstudio.BuildConfig
import im.hiroki.rfcardstudio.modem.RootShell
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The KernelSU module `rfcard_nvbk` that serves patched NV backups to the modem (qcom-rfcard-efs-override
 * tools/nvbk_module, docs/findings.md 2026-12-17). The partitions are never written: the phone's kernel may refuse that
 * (Baseband-guard), and a module can simply be taken away. At KernelSU's post-mount stage, after every module's
 * post-fs-data and before `rmt_storage` starts, its script attaches each image to a loop device and points the
 * by-name link `rmt_storage` opens at it, but only when what the link shows reads exactly as the image it was built
 * from. The modem then restores the twins' calibration itself at every start, and no limit on B28 ([BandRange]). Removing the module and restarting the
 * phone gives the stock bytes back.
 */
object NvbkModule {
    const val ID = "rfcard_nvbk"
    private const val MODULES = "/data/adb/modules/$ID"
    private const val UPDATE = "/data/adb/modules_update/$ID"
    private const val KSUD = "/data/adb/ksud"
    private const val BY_NAME = "/dev/block/bootdevice/by-name"
    const val RFNV = "/nv/item_files/rfnv/"

    fun rfnvPath(item: Int) = RFNV + "%08d".format(item)

    enum class State {
        /** No module. */
        NONE,

        /** Installed or changed; it acts from the next start of the phone. */
        PENDING,

        /** Marked for removal at the next start. */
        REMOVING,

        /** Serving, and the modem restored the twins' calibration. */
        ACTIVE,

        /** Installed, but the calibration is not what it should be: see [Status.detail]. */
        FAILED,
    }

    /** [outdated]: the module's scripts are not the ones this app installs; building it again brings them. */
    class Status(val state: State, val conf: Map<String, String>, val detail: String, val outdated: Boolean = false) {
        val twins: Map<Int, Int> get() = conf["TWINS"].orEmpty().split(',').filter { ':' in it }
            .associate { it.substringBefore(':').toInt() to it.substringAfter(':').toInt() }
        val donor: String? get() = conf["DONOR"]?.takeIf { it.isNotEmpty() }
        val rfid: Int? get() = conf["STATIC_RFID"]?.toIntOrNull()
        /** The module was built by a version that looks for a limit on B28 in the backups, and takes it out. */
        val looksForLimit: Boolean get() = "B28_LIMIT" in conf
        /** Item -> SHA-256 of the calibration file the modem should restore. */
        val files: Map<Int, String> get() = conf["RFNV"].orEmpty().split(',').filter { ':' in it }
            .associate { it.substringBefore(':').toInt() to it.substringAfter(':') }
    }

    class Refused(message: String) : IllegalStateException(message)

    private fun sh(command: String, timeoutMs: Long = 30_000): String {
        val result = RootShell.run(command, timeoutMs)
        if (result.code != 0) throw Refused("`${command.take(80)}` failed (${result.code}): ${result.out.trim().take(300)}")
        return result.out
    }

    private fun exists(path: String) = RootShell.run("[ -e '$path' ]").code == 0

    /** Why this phone cannot have the module; null when it can. */
    fun unsupported(): String? = when {
        RootShell.run("[ -x $KSUD ]").code != 0 -> "needs KernelSU (no $KSUD)"
        !exists("$BY_NAME/oplusdycnvbk") -> "no OPLUS NV backup partition ($BY_NAME/oplusdycnvbk)"
        else -> null
    }

    private fun slot() = sh("getprop ro.boot.slot_suffix").trim()

    /** The device behind [link] that this module would build on: its own loop device stripped, fix-signal's kept. */
    private fun baseDevice(link: String): String {
        val target = sh("readlink -f '$link'").trim()
        val real = target.removeSuffix("_rfc")
        // Under this module a fix-signal-oneplus13 loop device ("<partition>_mod") may be serving the static image.
        return if (real != target && RootShell.run("[ -b '${real}_mod' ]").code == 0) "${real}_mod" else real
    }

    private fun readDevice(context: Context, device: String, name: String): ByteArray {
        val file = File(context.cacheDir, name)
        file.delete()
        sh("dd if='$device' of='${file.absolutePath}' bs=1048576 2>/dev/null && chmod 0644 '${file.absolutePath}'", 60_000)
        return file.readBytes().also { file.delete() }
    }

    /**
     * Both backups, dynamic and static, as the modem restores from them now (this module's own images left out): read
     * only, each null when its link is not there, and read whatever they hold ([SubbandCheck] says what is wrong).
     */
    fun images(context: Context): Pair<SubbandCheck.Image?, SubbandCheck.Image?> {
        fun read(link: String, name: String): SubbandCheck.Image? {
            if (!exists(link)) return null
            val device = runCatching { baseDevice(link) }.getOrNull()
            return try {
                SubbandCheck.Image(device, readDevice(context, device ?: link, name), null)
            } catch (failure: Exception) {
                SubbandCheck.Image(device, null, failure.message ?: failure.javaClass.simpleName)
            }
        }
        val slot = runCatching { slot() }.getOrDefault("")
        return read("$BY_NAME/oplusdycnvbk", "check-dynamic.img") to read("$BY_NAME/oplusstanvbk$slot", "check-static.img")
    }

    private fun readConf(dir: String): Map<String, String> {
        val text = RootShell.run("cat '$dir/images.conf' 2>/dev/null").out
        return text.lines().filter { '=' in it }.associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
    }

    private val SCRIPTS = listOf("post-mount.sh", "service.sh")

    private fun script(context: Context, name: String) = context.assets.open("nvbk_module/$name").use { it.readBytes() }

    /** Whether a script of the installed module differs from the one in this app. */
    private fun outdated(context: Context): Boolean {
        val installed = RootShell.run("cd '$MODULES' && sha256sum ${SCRIPTS.joinToString(" ")}").out.lines()
            .mapNotNull { line -> line.trim().split(Regex("\\s+")).takeIf { it.size == 2 }?.let { it[1].removePrefix("*") to it[0] } }.toMap()
        return SCRIPTS.any { installed[it] != OemNvbk.hex(OemNvbk.sha256(script(context, it))) }
    }

    /**
     * Where the module stands. [efsSha] gives the SHA-256 of an EFS calibration file (null when it cannot be read);
     * the module is ACTIVE only when the links point at its devices and every file it built is what EFS holds.
     */
    fun status(context: Context, efsSha: (Int) -> String?): Status {
        val installed = exists(MODULES)
        val update = exists(UPDATE) || exists("$MODULES/update")
        if (!installed && !exists(UPDATE)) return Status(State.NONE, emptyMap(), "")
        if (exists("$MODULES/remove")) return Status(State.REMOVING, readConf(MODULES), "")
        if (update) return Status(State.PENDING, readConf(if (exists(UPDATE)) UPDATE else MODULES), "")
        val conf = readConf(MODULES)
        val log = RootShell.run("cat '$MODULES/post-mount.log' 2>/dev/null").out.trim()
        if (exists("$MODULES/disable")) return Status(State.FAILED, conf, "disabled in KernelSU")
        val problems = mutableListOf<String>()
        fun served(link: String, sha: String?) {
            if (sha.isNullOrEmpty()) return
            val target = RootShell.run("readlink -f '$link'").out.trim()
            if (!target.endsWith("_rfc")) problems += "$link -> $target"
        }
        served("$BY_NAME/oplusdycnvbk", conf["DYN_SHA"])
        if (!conf["STATIC_SHA"].isNullOrEmpty()) served("$BY_NAME/oplusstanvbk${slot()}", conf["STATIC_SHA"])
        val status = Status(State.ACTIVE, conf, log, outdated(context))
        for ((item, sha) in status.files) {
            val got = efsSha(item)
            if (got != sha) problems += "${rfnvPath(item)}: ${got?.take(8) ?: "unreadable"}, built ${sha.take(8)}"
        }
        if (status.files.isEmpty()) problems += "images.conf lists no calibration files"
        return if (problems.isEmpty()) status else Status(State.FAILED, conf, (problems + log.lines().filter { it.startsWith("skip") }).joinToString("\n"))
    }

    /** The module zip: the scripts from the app's assets, the images and images.conf. */
    fun zip(context: Context, dynamic: ByteArray, static: ByteArray?, plan: SubbandCal.Plan, donor: String, twins: Map<Int, Int>): ByteArray {
        fun sha(data: ByteArray) = OemNvbk.hex(OemNvbk.sha256(data))
        val conf = buildString {
            appendLine("DYN_SHA=${plan.dynamic?.let(::sha).orEmpty()}")
            appendLine("DYN_BASE_SHA=${sha(dynamic)}")
            appendLine("STATIC_SHA=${plan.static?.let(::sha).orEmpty()}")
            appendLine("STATIC_BASE_SHA=${static?.let(::sha).orEmpty()}")
            appendLine("STATIC_RFID=${plan.rfid ?: ""}")
            appendLine("B28_LIMIT=${plan.lifted?.let { "${it.first}-${it.last}" }.orEmpty()}")
            appendLine("DONOR=$donor")
            appendLine("TWINS=${twins.entries.joinToString(",") { "${it.key}:${it.value}" }}")
            appendLine("RFNV=${plan.files.entries.joinToString(",") { "${it.key}:${sha(it.value)}" }}")
        }
        val prop = """
            id=$ID
            name=RF card NV backup override
            version=v${BuildConfig.VERSION_NAME}
            versionCode=${BuildConfig.VERSION_CODE}
            author=RFCard Studio
            description=Serves the RF calibration RFCard Studio built for the B28 / n28 sub-band paths ${twins.values.sorted().joinToString()} through patched NV backups (loop devices; no partition is written). Remove it in RFCard Studio.
        """.trimIndent() + "\n"
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun put(name: String, data: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
            put("module.prop", prop.toByteArray())
            put("images.conf", conf.toByteArray())
            for (script in SCRIPTS) put(script, script(context, script))
            plan.dynamic?.let { put("nvbk/oplusdycnvbk.img", it) }
            plan.static?.let { put("nvbk/oplusstanvbk.img", it) }
        }
        return out.toByteArray()
    }

    /** Installs [zip] with ksud; it acts from the next start of the phone. */
    fun install(context: Context, zip: ByteArray) {
        val file = File(context.cacheDir, "$ID.zip")
        file.writeBytes(zip)
        try {
            val out = sh("$KSUD module install '${file.absolutePath}'", 120_000)
            if (!out.contains("success", ignoreCase = true) && !out.contains("complete", ignoreCase = true)) throw Refused("ksud: ${out.trim().takeLast(300)}")
        } finally {
            file.delete()
        }
    }

    /** Marks the module for removal; it goes at the next start of the phone. */
    fun uninstall() {
        sh("$KSUD module uninstall $ID")
    }

    /** Restarts the phone. */
    fun reboot() {
        RootShell.run("svc power reboot || reboot")
    }
}
