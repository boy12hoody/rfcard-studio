package com.efira.app.modem.qc.rfcard

import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * zlib (de)compression for the RF card DATs, matching Python's `zlib.compress(raw, 6)` / `zlib.decompress`
 * (qcom-rfcard-efs-override tools/res_roundtrip.py build_dat and verify): level 6, zlib wrapper, the default
 * window and memory level, so the output is byte for byte what the Python tools produce.
 */
internal object RfCardZlib {

    /** Python's `zlib.compress(data, 6)` (res_roundtrip.py build_dat). */
    fun deflate(data: ByteArray): ByteArray {
        val deflater = Deflater(6)
        try {
            deflater.setInput(data)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n <= 0) throw DataFormatException("deflater stalled")
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    /** Python's `zlib.decompress(data[offset..])` — a zlib-wrapped stream; raises on truncation like zlib.error. */
    fun decompress(data: ByteArray, offset: Int): ByteArray {
        val inflater = Inflater()
        try {
            inflater.setInput(data, offset, data.size - offset)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n == 0) {
                    throw DataFormatException(
                        if (inflater.needsInput()) "truncated zlib stream" else "stalled zlib stream",
                    )
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            inflater.end()
        }
    }
}
