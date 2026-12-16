package im.hiroki.rfcardstudio.modem

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Process
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A read-only backup of the modem's own partitions (root): modemst1 and modemst2 (the two live EFS copies), fsg (the
 * golden copy) and fsc, which hold everything the modem keeps of itself, IMEI and calibration included. One zip with the
 * images, manifest.json (sizes and SHA-256) and README.txt on putting them back by hand, in Download/RFCardStudio, so it
 * outlives the app.
 */
class PartitionBackups(private val context: Context) {
    class Backup(val name: String, val madeAt: Long, val uri: Uri)

    private val notes = context.getSharedPreferences("backup", Context.MODE_PRIVATE)

    /** The newest backup this installation made, if its file is still there. */
    fun newest(): Backup? {
        val uri = notes.getString("uri", null)?.let(Uri::parse) ?: return null
        val there = runCatching { context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize > 0 } }.getOrNull() == true
        return if (there) Backup(notes.getString("name", "").orEmpty(), notes.getLong("at", 0), uri) else null
    }

    /** Reads the partitions and writes the zip. Blocking, a few seconds. */
    fun make(): Backup {
        try {
            return take()
        } catch (failure: StudioError) {
            throw failure
        } catch (failure: Exception) {
            throw StudioError(StudioError.Kind.BACKUP, failure.message ?: failure.javaClass.simpleName, failure)
        }
    }

    private fun take(): Backup {
        val work = File(context.cacheDir, "partition_backup").apply { deleteRecursively(); mkdirs() }
        try {
            val uid = Process.myUid()
            val read = ArrayList<JSONObject>()
            for (name in PARTITIONS) {
                val image = File(work, "$name.img")
                // The image goes to the app's cache; the partition's size and the copy's hash are reported.
                val script = "f=\$(ls /dev/block/by-name/$name /dev/block/bootdevice/by-name/$name 2>/dev/null | head -1); [ -n \"\$f\" ] || exit 3; " +
                    "r=\$(readlink -f \$f); dd if=\$r of='${image.absolutePath}' bs=1048576 2>/dev/null && chown $uid:$uid '${image.absolutePath}' && " +
                    "echo \"\$(blockdev --getsize64 \$r) \$(sha256sum '${image.absolutePath}' | cut -d' ' -f1) \$r\""
                val result = RootShell.run(script, 60_000)
                if (result.code == 3) continue
                val parts = result.out.trim().split(" ")
                if (result.code != 0 || parts.size < 3 || parts[0].toLongOrNull() != image.length() || image.length() == 0L) {
                    throw StudioError(StudioError.Kind.BACKUP, name)
                }
                read += JSONObject().put("name", name).put("size", image.length()).put("sha256", parts[1]).put("device", parts[2])
            }
            // Without the live copies it would not be a backup.
            if (read.none { it.getString("name") == "modemst1" }) throw StudioError(StudioError.Kind.BACKUP, "modemst1")
            return save(work, read)
        } finally {
            work.deleteRecursively()
        }
    }

    private fun save(work: File, read: List<JSONObject>): Backup {
        val now = System.currentTimeMillis()
        val name = "modem_partitions_${Build.MODEL.replace(Regex("[^A-Za-z0-9]+"), "-")}_" +
            SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(Date(now)) + ".zip"
        val manifest = JSONObject()
            .put("made", now)
            .put("maker", Build.MANUFACTURER).put("model", Build.MODEL).put("device", Build.DEVICE)
            .put("fingerprint", Build.FINGERPRINT)
            .put("baseband", Build.getRadioVersion().orEmpty())
            .put("partitions", JSONArray(read))
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/RFCardStudio")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw StudioError(StudioError.Kind.BACKUP, "Download/RFCardStudio")
        try {
            val out = resolver.openOutputStream(uri) ?: throw StudioError(StudioError.Kind.BACKUP, name)
            ZipOutputStream(out.buffered()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifest.toString(2).toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("README.txt"))
                zip.write(readme(read.map { it.getString("name") }).toByteArray())
                zip.closeEntry()
                for (part in read) {
                    val image = File(work, part.getString("name") + ".img")
                    zip.putNextEntry(ZipEntry(image.name))
                    image.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (failure: Exception) {
            // Cut short (no space left), it would pass for a backup.
            runCatching { resolver.delete(uri, null, null) }
            throw failure
        }
        notes.edit().putString("uri", uri.toString()).putString("name", name).putLong("at", now).apply()
        return Backup(name, now, uri)
    }

    private fun readme(names: List<String>): String = buildString {
        appendLine("RFCard Studio: a backup of the modem's partitions (${names.joinToString(", ")}) of this phone: ${Build.MANUFACTURER} ${Build.MODEL}.")
        appendLine("They hold all the modem keeps of itself: its file system (NV settings), the IMEI and the radio calibration. Keep it private.")
        appendLine("Put back ONLY on this same phone, with root, the phone then rebooted:")
        for (name in names) appendLine("  dd if=$name.img of=/dev/block/by-name/$name")
        appendLine("Check the images against manifest.json (sha256sum) before writing them.")
    }

    private companion object {
        val PARTITIONS = listOf("modemst1", "modemst2", "fsg", "fsc")
    }
}
