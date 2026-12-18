package im.hiroki.rfcardstudio.diag

import im.hiroki.rfcardstudio.rfcard.RfCardPhone
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/** adb is missing, sees no phone, or the phone gave no root. */
class AdbProblem(val kind: Kind, detail: String = "") : IOException(if (detail.isEmpty()) kind.name else "${kind.name}: $detail") {
    val detail: String = detail

    enum class Kind { NO_ADB, NO_PHONE, SEVERAL_PHONES, UNAUTHORIZED, NO_ROOT, NO_DIAG_TOOL, NO_CARD_FILES, FAILED }
}

/**
 * A rooted phone through adb: the phone's own `diag_socket_log` connects its DIAG port to a socket here (over
 * `adb reverse`), as the README of qcom-rfcard-efs-override sets it up by hand, and the RF card files are read with a
 * root shell. The phone's USB setting stays as it is.
 */
open class Adb(private val program: String, private val serial: String? = null, private val settleMs: Long = 1_500) {

    class Output(val out: String, val err: String, val code: Int)

    class Device(val serial: String, val state: String, val model: String)

    private fun command(args: List<String>): List<String> = listOf(program) + (serial?.let { listOf("-s", it) } ?: emptyList()) + args

    @Volatile private var serverStarted = false

    /**
     * Starts adb's server with nowhere to write to, before anything else is asked. The first adb command starts the
     * server as its child, and on Windows that child keeps the command's output open for as long as it lives: a reader
     * waiting for the end of the output would wait for the server to end.
     */
    private fun startServer() {
        if (serverStarted) return
        try {
            val process = ProcessBuilder(command(listOf("start-server")))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            process.outputStream.close()
            if (!process.waitFor(20, TimeUnit.SECONDS)) process.destroyForcibly()
        } catch (missing: IOException) {
            throw AdbProblem(AdbProblem.Kind.NO_ADB, missing.message.orEmpty())
        }
        serverStarted = true
    }

    open fun run(vararg args: String, input: String? = null, timeoutMs: Long = 30_000): Output {
        // `version` asks the server nothing, and is how an adb is tried that may not be the one in use.
        if (args.firstOrNull() != "version") startServer()
        val process = try {
            ProcessBuilder(command(args.toList())).start()
        } catch (missing: IOException) {
            throw AdbProblem(AdbProblem.Kind.NO_ADB, missing.message.orEmpty())
        }
        // Read as it comes, so what was said is there even if the output is never closed.
        val out = StringBuffer()
        val err = StringBuffer()
        fun reader(from: java.io.InputStream, into: StringBuffer) = Thread {
            runCatching {
                from.reader().use { stream ->
                    val piece = CharArray(8_192)
                    while (true) {
                        val count = stream.read(piece)
                        if (count < 0) break
                        into.append(piece, 0, count)
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val readers = listOf(reader(process.inputStream, out), reader(process.errorStream, err))
        runCatching { process.outputStream.use { stream -> input?.let { stream.write(it.toByteArray()) } } }
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            throw AdbProblem(AdbProblem.Kind.FAILED, "adb ${args.firstOrNull()} did not end in ${timeoutMs / 1000} s")
        }
        readers.forEach { it.join(2_000) }
        return Output(out.toString(), err.toString(), process.exitValue())
    }

    fun devices(): List<Device> = run("devices", "-l").out.lineSequence().drop(1).mapNotNull { line ->
        val words = line.trim().split(Regex("\\s+"))
        if (words.size < 2) null else Device(words[0], words[1], words.firstOrNull { it.startsWith("model:") }?.substringAfter(':').orEmpty())
    }.toList()

    /** The one phone to talk to; throws when there is none, several, or it has not allowed this computer. */
    fun phone(): Device {
        val all = devices()
        val device = when {
            serial != null -> all.firstOrNull { it.serial == serial } ?: throw AdbProblem(AdbProblem.Kind.NO_PHONE, serial)
            all.isEmpty() -> throw AdbProblem(AdbProblem.Kind.NO_PHONE)
            all.size > 1 -> throw AdbProblem(AdbProblem.Kind.SEVERAL_PHONES, all.joinToString { it.serial })
            else -> all.single()
        }
        if (device.state != "device") throw AdbProblem(AdbProblem.Kind.UNAUTHORIZED, "${device.serial} is ${device.state}")
        return device
    }

    /**
     * Restarts the phone into factory test mode. An OPLUS phone that still allows it comes up with a dark screen and a
     * line of Chinese text instead of Android, and may then show its DIAG interface without root ([enableDiag]); on
     * newer firmware it just restarts.
     */
    fun rebootFtm() = run("reboot", "ftm").let { if (it.code != 0) throw AdbProblem(AdbProblem.Kind.FAILED, (it.err + it.out).trim().take(200)) }

    /** Restarts the phone normally: the way out of factory test mode. */
    fun reboot() = run("reboot").let { if (it.code != 0) throw AdbProblem(AdbProblem.Kind.FAILED, (it.err + it.out).trim().take(200)) }

    /** Whether adb sees a phone it may talk to, looked for a few times: after a restart it takes a moment. */
    fun waitForPhone(tries: Int = 10): Boolean {
        repeat(tries) { attempt ->
            if (runCatching { phone() }.isSuccess) return true
            if (attempt < tries - 1) Thread.sleep(settleMs)
        }
        return false
    }

    /**
     * Asks the phone, as the shell user it is, to put its DIAG interface beside adb (the USB setting people use in
     * factory test mode). True when the setting took; whether the interface is there is for the caller to look.
     */
    fun enableDiag(): Boolean {
        for (functions in DIAG_SETTINGS) {
            run("shell", "setprop", "sys.usb.config", functions, timeoutMs = 10_000)
            // USB comes back with other interfaces, and adb with it.
            repeat(6) {
                Thread.sleep(settleMs)
                val now = runCatching { run("shell", "getprop", "sys.usb.config", timeoutMs = 5_000).out.trim() }.getOrDefault("")
                if (now.split(',').contains("diag")) return true
            }
        }
        return false
    }

    /** Runs [script] in a root shell on the phone and gives what it printed. */
    fun root(script: String, timeoutMs: Long = 30_000): Output =
        run("shell", "su", "-c", "sh", input = script + "\n", timeoutMs = timeoutMs)

    /** Throws unless the phone gives this computer a root shell. */
    fun requireRoot() {
        val result = root("id -u")
        if (result.out.trim() != "0") throw AdbProblem(AdbProblem.Kind.NO_ROOT, (result.err + result.out).trim().take(200))
    }

    /** The phone's RF card files, read as root: path → bytes, with the card each one is ([RfCardPhone.pick]). */
    fun cards(): Map<String, ByteArray> {
        phone()
        requireRoot()
        val listing = root(RfCardPhone.cardListScript()).out
        val paths = RfCardPhone.parseListing(listing).values.flatten()
        if (paths.isEmpty()) throw AdbProblem(AdbProblem.Kind.NO_CARD_FILES)
        val read = RfCardPhone.parseDump(root(RfCardPhone.readScript(paths), 180_000).out)
        val missing = paths.filter { it !in read }
        if (missing.isNotEmpty()) throw AdbProblem(AdbProblem.Kind.NO_CARD_FILES, missing.joinToString { it.substringAfterLast('/') })
        return read
    }

    /**
     * Has the phone's `diag_socket_log` connect its DIAG port to a socket on this computer and gives that as a link.
     * Closing the link stops the tool on the phone and takes the port forwarding away again.
     */
    fun diagLink(waitMs: Int = 15_000): DiagLink {
        phone()
        requireRoot()
        if (root("[ -x $DIAG_TOOL ] && echo there").out.trim() != "there") throw AdbProblem(AdbProblem.Kind.NO_DIAG_TOOL, DIAG_TOOL)
        val server = SocketLink.listen()
        val port = server.localPort
        fun undo() {
            // Only the one started for this port: another program's diag_socket_log is left alone.
            runCatching { root("for p in \$(pidof diag_socket_log); do tr '\\0' ' ' < /proc/\$p/cmdline | grep -q -- '-p $port ' && kill \$p; done") }
            runCatching { run("reverse", "--remove", "tcp:$port") }
        }
        try {
            run("reverse", "tcp:$port", "tcp:$port").let { if (it.code != 0) throw AdbProblem(AdbProblem.Kind.FAILED, it.err.trim()) }
            root("nohup $DIAG_TOOL -a 127.0.0.1 -p $port -r 3 >/dev/null 2>&1 &")
            server.soTimeout = waitMs
            val socket = try {
                server.accept()
            } catch (late: SocketTimeoutException) {
                throw AdbProblem(AdbProblem.Kind.FAILED, "the phone's diag_socket_log did not connect in ${waitMs / 1000} s")
            }
            return SocketLink(socket) { undo() }
        } catch (failure: Exception) {
            undo()
            throw failure
        } finally {
            runCatching { server.close() }
        }
    }

    companion object {
        /** USB settings with the DIAG interface: the short one OPLUS's own factory scripts set, then the long one of the guides. */
        val DIAG_SETTINGS = listOf("diag,adb", "diag,diag_mdm,qdss,qdss_mdm,serial_cdev,dpl,rmnet,adb")

        /** Qualcomm's own tool in the vendor partition: it connects the DIAG port to a TCP socket. */
        const val DIAG_TOOL = "/vendor/bin/diag_socket_log"

        /**
         * Where adb is: on the PATH, where the Android SDK and the usual package managers put it, or else the one that
         * came with this app ([bundled]). A program started from the Finder or the Start menu does not get the shell's
         * PATH. The computer's own adb comes first: two versions take the adb server from each other.
         */
        fun find(): String? {
            val home = System.getProperty("user.home").orEmpty()
            val folders = System.getenv("PATH").orEmpty().split(File.pathSeparator) + listOfNotNull(
                System.getenv("ANDROID_HOME")?.let { "$it/platform-tools" },
                System.getenv("ANDROID_SDK_ROOT")?.let { "$it/platform-tools" },
                "$home/Library/Android/sdk/platform-tools", "$home/Android/Sdk/platform-tools",
                "$home/AppData/Local/Android/Sdk/platform-tools", "/opt/homebrew/bin", "/usr/local/bin", "/usr/bin",
            )
            return folders.filter { it.isNotBlank() }.map { File(it, NAME) }.firstOrNull { it.canExecute() }?.absolutePath ?: bundled()
        }

        /** The adb packaged with the app (desktop/build.gradle.kts, -PbundleAdb); null when it was packaged without. */
        fun bundled(): String? {
            val resources = System.getProperty("compose.application.resources.dir") ?: return null
            val adb = File(resources, "adb/$NAME")
            if (!adb.isFile) return null
            if (!adb.canExecute()) runCatching { adb.setExecutable(true, false) }
            return adb.takeIf { it.canExecute() }?.absolutePath
        }

        private val NAME = if (System.getProperty("os.name").orEmpty().startsWith("Windows")) "adb.exe" else "adb"
    }
}
