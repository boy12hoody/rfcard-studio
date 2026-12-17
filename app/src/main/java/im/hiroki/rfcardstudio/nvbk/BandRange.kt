package im.hiroki.rfcardstudio.nvbk

import im.hiroki.rfcardstudio.rfcard.putU32le
import im.hiroki.rfcardstudio.rfcard.u32le

/**
 * `/nv/item_files/modem/lte/ML1/update_band_range`, the EFS item that limits LTE bands to part of their EARFCNs:
 * `<u32 count>` and three `<u32 band><u32 first><u32 last>` entries, the unused ones zero. Firmware for China has
 * 28: 9210-9510 there, sub-band A only, and so has the static NV backup fix-signal-oneplus13 serves. The modem then
 * never searches B28 above 788 MHz, whatever the RF card says (qcom-rfcard-efs-override docs/findings.md, 2026-12-17),
 * so the sub-band module takes band 28's entry out of the backups it serves.
 */
object BandRange {
    const val PATH = "/nv/item_files/modem/lte/ML1/update_band_range"
    const val B28 = 28
    private val PATHS = setOf(PATH, PATH + "_Subscription01")
    private const val ENTRIES = 3
    private const val SIZE = 4 + 12 * ENTRIES

    data class Entry(val band: Int, val first: Int, val last: Int)

    fun read(data: ByteArray): List<Entry> {
        if (data.size != SIZE) throw IllegalArgumentException("update_band_range has ${data.size} bytes, not $SIZE")
        val count = u32le(data, 0)
        if (count > ENTRIES) throw IllegalArgumentException("update_band_range counts $count bands")
        return List(count.toInt()) { i -> Entry(u32le(data, 4 + 12 * i).toInt(), u32le(data, 8 + 12 * i).toInt(), u32le(data, 12 + 12 * i).toInt()) }
    }

    /** What [data] limits [band] to; null when it does not, or is not such an item. */
    fun limit(data: ByteArray?, band: Int = B28): Entry? = data?.let { runCatching { read(it) }.getOrNull() }?.firstOrNull { it.band == band }

    /** [data] without [band]'s entries, at the same length, so that nothing else in a sub-file moves. */
    fun without(data: ByteArray, band: Int = B28): ByteArray {
        val kept = read(data).filter { it.band != band }
        val out = ByteArray(SIZE)
        putU32le(out, 0, kept.size.toLong())
        kept.forEachIndexed { i, entry ->
            putU32le(out, 4 + 12 * i, entry.band.toLong())
            putU32le(out, 8 + 12 * i, entry.first.toLong())
            putU32le(out, 12 + 12 * i, entry.last.toLong())
        }
        return out
    }

    /** The limits on [band] the image restores in the sub-files of [rfids]. */
    fun limits(image: ByteArray, rfids: Set<Int>, band: Int = B28): List<Entry> = OemNvbk.subFiles(image).filter { it.rfid in rfids }
        .flatMap { it.records }.mapNotNull(OemNvbk::fileData).filter { it.path in PATHS }.mapNotNull { limit(it.data, band) }

    /** [image] without [band]'s limit in the sub-files of [rfids] (oem_nvbk_patch.py --lift-band); null when it has none. */
    fun lift(image: ByteArray, rfids: Set<Int>, band: Int = B28): ByteArray? {
        if (limits(image, rfids, band).isEmpty()) return null
        return OemNvbk.patchFiles(image, rfids) { path, data -> if (path in PATHS && limit(data, band) != null) without(data, band) else null }
    }
}
