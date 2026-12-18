package im.hiroki.rfcardstudio.modem

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * What a person can send back when the modem crashes or a band will not connect: why the modem crashed (the kernel's
 * log, which goes with a restart of the phone, and OPLUS's own record, which stays), what the phone is, what the
 * networks have it on, and the override in place, as a zip in Download/RFCardStudio. No IMEI, phone number or cell
 * identity goes in: an RF card names paths and combos, and of the cells only bands, channels and bandwidths are taken.
 */
object DiagnosticReport {
    class Saved(val name: String, val uri: Uri)

    /** When (milliseconds since 1970) and why the modem crashed, by OPLUS's record. */
    class Past(val at: Long, val reason: String) {
        val injected get() = "injected" in reason || "err_inject" in reason
    }

    /**
     * OPLUS firmware keeps its events in /data/persist_log/stamp/stamp.db; a modem crash is event 053700, a row of
     * timestamp, day, firmware, hour, event and a JSON with ModemReason (`fid:<n>;cause:<file>:<line>:<text>`). The rows
     * are plain text in the file, read here as such: the phone has no sqlite3. Nothing on other firmware.
     */
    private const val HISTORY =
        "grep -a -o -E '[0-9]{13}[^{]{0,120}053700\\{[^}]*ModemReason[^}]*\\}' /data/persist_log/stamp/stamp.db 2>/dev/null"

    private val ROW = Regex("""^(\d{13}).*?053700\{.*?"ModemReason":"((?:[^"\\]|\\.)*)"""")

    fun parseHistory(out: String): List<Past> = out.lines().mapNotNull { line ->
        val (at, reason) = ROW.find(line.trim())?.destructured ?: return@mapNotNull null
        // JSON's escapes, of which the record uses the slash's and the quote's.
        val plain = reason.replace("\\/", "/").replace("\\\"", "\"")
        Past(at.toLong(), plain.substringAfter("cause:", plain))
    }.sortedBy { it.at }

    /** Empty where the record is not there or cannot be read. Blocking. */
    fun history(): List<Past> = runCatching { parseHistory(RootShell.run(HISTORY).out) }.getOrDefault(emptyList())

    /** The kernel's lines on crashed processors, as they are ([ModemCrashes.PROBE]), the last sixty. Blocking. */
    fun kernelLines(): List<String> = runCatching {
        RootShell.run(ModemCrashes.PROBE + " | tail -n 60").out.lines().filter { it.isNotBlank() }
    }.getOrDefault(emptyList())

    /** Seconds of the kernel's clock now, to place its lines in time. Blocking. */
    fun uptime(): String = runCatching { RootShell.run("cat /proc/uptime").out.trim().substringBefore(' ') }.getOrDefault("")

    /** Band, channel, bandwidth and technology of what each SIM is on; the cells' identities are left out. */
    private val RADIO = Regex(
        "mChannelNumber=[0-9-]+|mCellBandwidths=\\[[^]]*]|mBands ?= ?\\[[^]]*]|mNrArfcn ?= ?[0-9]+|mEarfcn ?= ?[0-9]+|mBandwidth ?= ?[0-9]+" +
            "|accessNetworkTechnology=[A-Z_0-9]+|nrState=[A-Z_]+|isUsingCarrierAggregation ?= ?[a-z]+|mNrFrequencyRange=[0-9-]+" +
            "|mConnectionStatus=[A-Za-z]+,mCellBandwidthDownlinkKhz=[0-9]+",
    )

    /** Telephony's state by SIM slot: of each of its fields that names a band or a channel, those values. Blocking. */
    fun radio(): List<String> = runCatching { parseRadio(RootShell.run("dumpsys telephony.registry", 15_000).out) }.getOrDefault(emptyList())

    fun parseRadio(out: String): List<String> = out.split(Regex("(?m)^ *Phone Id=")).drop(1).flatMap { part ->
        val lines = part.lines()
        // The slot's fields are the lines set in below it; what follows the last slot is other state.
        val fields = lines.drop(1).takeWhile { it.startsWith("    ") || it.isBlank() }
        listOf("SIM slot ${lines.first().trim()}") + fields.mapNotNull { line ->
            val found = RADIO.findAll(line).map { it.value.replace(" ", "") }.toList()
            if (found.isEmpty()) null else "  ${line.trim().substringBefore('=')}: ${found.joinToString(" ")}"
        }
    }

    fun time(at: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date(at))

    /** The zip of [text] (report.txt) and [files] in Download/RFCardStudio. Blocking. */
    fun save(context: Context, text: String, files: Map<String, ByteArray>): Saved {
        val name = "report_${Build.MODEL.replace(Regex("[^A-Za-z0-9]+"), "-")}_" +
            SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(Date()) + ".zip"
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/RFCardStudio")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw java.io.IOException("Download/RFCardStudio")
        try {
            val out = resolver.openOutputStream(uri) ?: throw java.io.IOException(name)
            ZipOutputStream(out.buffered()).use { zip ->
                zip.putNextEntry(ZipEntry("report.txt"))
                zip.write(text.toByteArray())
                zip.closeEntry()
                for ((file, bytes) in files) {
                    zip.putNextEntry(ZipEntry(file))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (failure: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw failure
        }
        return Saved(name, uri)
    }
}
