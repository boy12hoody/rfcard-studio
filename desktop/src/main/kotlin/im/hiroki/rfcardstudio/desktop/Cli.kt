package im.hiroki.rfcardstudio.desktop

import im.hiroki.rfcardstudio.diag.Adb
import im.hiroki.rfcardstudio.diag.Connection
import im.hiroki.rfcardstudio.diag.Efs
import im.hiroki.rfcardstudio.diag.SerialLink
import im.hiroki.rfcardstudio.diag.UsbLink
import im.hiroki.rfcardstudio.diag.withEfs
import im.hiroki.rfcardstudio.rfcard.RfCardPhone
import im.hiroki.rfcardstudio.rfcard.RfCardRffe
import java.io.File
import java.security.MessageDigest
import kotlin.system.exitProcess

/**
 * The same ways to the modem without the window, to see what a computer and a phone can do with each other:
 *
 *     ports                      what is plugged in: DIAG interfaces, serial ports that look like one, adb's phones
 *     scan                       the RF card in use (reads /rfc/rffe_scan/rffe_scan.dat)
 *     ls PATH | stat PATH | get PATH FILE
 *     probe [BYTES]              writes a file under /rfc/ (1500 bytes unless told), reads it back, and removes it again
 *     cards FOLDER               with --adb: copies the phone's RF card files to FOLDER
 *
 * Before the command: `--port auto|VID:PID[:IF]|COMn|/dev/ttyUSBn|tcp:HOST:PORT` (default auto), or `--adb [SERIAL]`
 * for a rooted phone.
 */
internal object Cli {
    fun run(args: List<String>): Int {
        var connection: Connection = Connection.Port("auto")
        val rest = ArrayDeque(args)
        while (rest.firstOrNull()?.startsWith("--") == true) {
            when (val option = rest.removeFirst()) {
                "--port" -> connection = Connection.Port(rest.removeFirstOrNull() ?: return usage())
                "--adb" -> {
                    val serial = rest.firstOrNull()?.takeIf { it !in COMMANDS }?.also { rest.removeFirst() }
                    connection = Connection.AdbRoot(Adb.find() ?: return fail("adb was not found"), serial)
                }
                else -> return fail("unknown option $option")
            }
        }
        val command = rest.removeFirstOrNull() ?: return usage()
        return try {
            when (command) {
                "ports" -> ports()
                "scan" -> withEfs(connection) { efs ->
                    val bytes = efs.read(RfCardPhone.SCAN_PATH) ?: return@withEfs fail("${RfCardPhone.SCAN_PATH} is not there")
                    val scan = RfCardRffe.parseScan(bytes)
                    println("${bytes.size} bytes, sha256 ${sha256(bytes)}")
                    println("RF card ${RfCardPhone.cardId(scan.card)}, ${scan.devices.size} RFFE devices")
                    0
                }
                "ls" -> withEfs(connection) { efs ->
                    efs.list(rest.removeFirstOrNull() ?: return@withEfs usage()).forEach { println("%06o %8d %s".format(it.mode, it.size, it.name)) }
                    0
                }
                "stat" -> withEfs(connection) { efs ->
                    val path = rest.removeFirstOrNull() ?: return@withEfs usage()
                    println(efs.stat(path)?.let { "$path: mode %o, ${it.size} bytes".format(it.mode) } ?: "$path: not there")
                    0
                }
                "get" -> withEfs(connection) { efs ->
                    val path = rest.removeFirstOrNull() ?: return@withEfs usage()
                    val file = File(rest.removeFirstOrNull() ?: return@withEfs usage())
                    val bytes = efs.read(path) ?: return@withEfs fail("$path is not there")
                    file.writeBytes(bytes)
                    println("${bytes.size} bytes, sha256 ${sha256(bytes)}")
                    0
                }
                "probe" -> {
                    val size = rest.removeFirstOrNull()?.let { it.toIntOrNull()?.takeIf { n -> n in 1..PROBE_MOST } ?: return usage() } ?: 1500
                    withEfs(connection) { probe(it, size) }
                }
                "cards" -> {
                    val adb = connection as? Connection.AdbRoot ?: return fail("cards needs --adb")
                    val folder = File(rest.removeFirstOrNull() ?: return usage()).apply { mkdirs() }
                    val files = Adb(adb.adb, adb.serial).cards()
                    files.forEach { (path, bytes) -> File(folder, path.substringAfterLast('/')).writeBytes(bytes) }
                    println("${files.size} card files in $folder")
                    0
                }
                else -> usage()
            }
        } catch (failure: Exception) {
            fail(failure.message ?: failure.javaClass.simpleName)
        }
    }

    /** A write the modem takes and gives back, on a file no card uses; nothing of it stays. */
    private fun probe(efs: Efs, size: Int): Int {
        val content = ByteArray(size) { (it * 17 + it / 251 + 3).toByte() }
        check(efs.stat(Efs.PROBE_PATH) == null) { "${Efs.PROBE_PATH} is there already" }
        efs.write(Efs.PROBE_PATH, content)
        val back = efs.read(Efs.PROBE_PATH)
        println("wrote ${content.size} bytes, read back ${back?.size}: ${if (back.contentEquals(content)) "the same" else "DIFFERENT"}")
        println("sync after the write: ${if (efs.sync()) "confirmed" else "not confirmed"}")
        val removed = efs.remove(Efs.PROBE_PATH)
        println("removed: $removed; there now: ${efs.stat(Efs.PROBE_PATH) != null}")
        println("sync after the removal: ${if (efs.sync()) "confirmed" else "not confirmed"}")
        return if (back.contentEquals(content) && removed && efs.stat(Efs.PROBE_PATH) == null) 0 else 1
    }

    private fun ports(): Int {
        val usb = UsbLink.ports()
        println("USB DIAG interfaces: " + if (usb.isEmpty()) "none" else usb.joinToString { "${it.id} (${it.label})" })
        UsbLink.describeAll().forEach { println("  $it") }
        println("Serial ports that look like DIAG: " + SerialLink.likely().joinToString().ifEmpty { "none" })
        val adb = Adb.find()
        if (adb == null) println("adb: not found")
        else println("adb ($adb): " + Adb(adb).devices().joinToString { "${it.serial} ${it.state} ${it.model}" }.ifEmpty { "no phone" })
        // The one that came with the app is used only where there is no other; it is tried here all the same.
        val bundled = Adb.bundled()
        println("adb that came with the app: " + if (bundled == null) "none" else "$bundled (${Adb(bundled).run("version").out.lineSequence().firstOrNull().orEmpty()})")
        return 0
    }

    /** No card file is larger than this; a probe has no reason to be. */
    private const val PROBE_MOST = 1 shl 20
    private val COMMANDS = setOf("ports", "scan", "ls", "stat", "get", "probe", "cards")

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun usage(): Int {
        System.err.println("usage: [--port SELECTOR | --adb [SERIAL]] ports | scan | ls PATH | stat PATH | get PATH FILE | probe [BYTES] | cards FOLDER")
        return 2
    }

    private fun fail(message: String): Int {
        System.err.println(message)
        return 1
    }

    fun main(args: Array<String>): Nothing = exitProcess(run(args.toList()))
}
