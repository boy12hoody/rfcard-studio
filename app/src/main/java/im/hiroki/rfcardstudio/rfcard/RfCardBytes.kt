package im.hiroki.rfcardstudio.rfcard

/**
 * Little-endian reads and writes of the fixed-width integers the RF card formats use (Python's `struct`
 * "<H"/"<I" in qcom-rfcard-efs-override's tools).
 */

/** Unsigned 16-bit little-endian (struct "<H"). */
internal fun u16le(data: ByteArray, offset: Int): Int {
    return (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
}

/** Unsigned 32-bit little-endian (struct "<I"); Long because the value is unsigned. */
internal fun u32le(data: ByteArray, offset: Int): Long {
    return (data[offset].toLong() and 0xFF) or
        ((data[offset + 1].toLong() and 0xFF) shl 8) or
        ((data[offset + 2].toLong() and 0xFF) shl 16) or
        ((data[offset + 3].toLong() and 0xFF) shl 24)
}

internal fun putU16le(data: ByteArray, offset: Int, value: Int) {
    data[offset] = (value and 0xFF).toByte()
    data[offset + 1] = ((value shr 8) and 0xFF).toByte()
}

internal fun putU32le(data: ByteArray, offset: Int, value: Long) {
    data[offset] = (value and 0xFF).toByte()
    data[offset + 1] = ((value shr 8) and 0xFF).toByte()
    data[offset + 2] = ((value shr 16) and 0xFF).toByte()
    data[offset + 3] = ((value shr 24) and 0xFF).toByte()
}

/** True when [data] holds [magic] at [offset] (Python's `blob[p_offset:p_offset + 4] == b"MCFG"` comparisons). */
internal fun startsWithMagic(data: ByteArray, offset: Int, magic: ByteArray): Boolean {
    if (offset < 0 || offset + magic.size > data.size) return false
    for (i in magic.indices) if (data[offset + i] != magic[i]) return false
    return true
}
