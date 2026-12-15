package com.efira.app.modem.qc.rfcard

import java.io.ByteArrayOutputStream

/**
 * The minimal protobuf reader and writer the RF card RES format needs, ported from qcom-rfcard-efs-override
 * tools/res_cht5cc.py (read_varint, encode_varint, protobuf_fields, replace_fields). RES is schema-less protobuf:
 * fields are located by number, and a replaced field keeps its key bytes while its value is re-encoded.
 */

/** One protobuf field (res_cht5cc.py protobuf_fields's tuples). */
class PbField(
    val number: Int,
    /** Wire type: 0 varint, 1 64-bit, 2 length-delimited, 5 32-bit. */
    val wire: Int,
    /** Offsets into the parsed data: the field's start, its key's end, its value's start and its end. */
    val start: Int,
    val keyEnd: Int,
    val valueStart: Int,
    val end: Int,
    /** The varint value (wire 0); null for the byte wire types. */
    val varint: Long?,
    /** The field's bytes (wire 1, 2, 5); null for varints. */
    val bytes: ByteArray?,
) {
    /** The bytes of a length-delimited field. */
    val valueBytes: ByteArray get() = requireNotNull(bytes) { "field $number is not length-delimited" }

    /** The value of a varint field. */
    val valueVarint: Long get() = requireNotNull(varint) { "field $number is not a varint" }

    /** Python's `old[6] == new[6]`: the same varint, or the same bytes. */
    fun sameValue(other: PbField): Boolean =
        varint == other.varint && (bytes?.contentEquals(other.bytes) ?: (other.bytes == null))
}

/** Reads a varint (res_cht5cc.py read_varint): at most 5 bytes, at most 35 bits (`shift < 35`). */
internal fun readVarint(data: ByteArray, pos: Int): Pair<Long, Int> {
    var value = 0L
    var shift = 0
    var at = pos
    while (at < data.size && shift < 35) {
        val byte = data[at].toInt()
        at++
        value = value or ((byte and 0x7F).toLong() shl shift)
        if (byte and 0x80 == 0) return value to at
        shift += 7
    }
    throw IllegalArgumentException("invalid varint")
}

/** Writes a varint (res_cht5cc.py encode_varint); the value must not be negative. */
internal fun encodeVarint(value: Long): ByteArray {
    val out = ArrayList<Byte>()
    var v = value
    while (v >= 0x80) {
        out.add(((v and 0x7F) or 0x80).toByte())
        v = v shr 7
    }
    out.add(v.toByte())
    return out.toByteArray()
}

/** Parses protobuf fields (res_cht5cc.py protobuf_fields). */
fun protobufFields(data: ByteArray): List<PbField> {
    val result = mutableListOf<PbField>()
    var pos = 0
    while (pos < data.size) {
        val start = pos
        val (key, afterKey) = readVarint(data, pos)
        pos = afterKey
        val keyEnd = pos
        val number = (key shr 3).toInt()
        val wire = (key and 7).toInt()
        when (wire) {
            0 -> {
                val (value, afterValue) = readVarint(data, pos)
                pos = afterValue
                result.add(PbField(number, wire, start, keyEnd, pos, pos, value, null))
            }
            1 -> {
                if (pos + 8 > data.size) throw IllegalArgumentException("truncated protobuf field")
                val bytes = data.copyOfRange(pos, pos + 8)
                pos += 8
                result.add(PbField(number, wire, start, keyEnd, pos, pos, null, bytes))
            }
            2 -> {
                val (size, afterSize) = readVarint(data, pos)
                pos = afterSize
                val valueStart = pos
                if (size > data.size.toLong() - pos) throw IllegalArgumentException("truncated length-delimited field")
                val bytes = data.copyOfRange(pos, pos + size.toInt())
                pos += size.toInt()
                result.add(PbField(number, wire, start, keyEnd, valueStart, pos, null, bytes))
            }
            5 -> {
                if (pos + 4 > data.size) throw IllegalArgumentException("truncated protobuf field")
                val bytes = data.copyOfRange(pos, pos + 4)
                pos += 4
                result.add(PbField(number, wire, start, keyEnd, pos, pos, null, bytes))
            }
            else -> throw IllegalArgumentException("unsupported protobuf wire type $wire")
        }
    }
    return result
}

/**
 * Re-encodes [data] with the given fields replaced (res_cht5cc.py replace_fields): [replacements] maps a field
 * number to its new value — a number for varint fields (wire 0), bytes for length-delimited ones (wire 2). Every
 * occurrence of a listed number is replaced, as in Python; every listed field must occur in [data]; fields outside
 * the map are copied as they are.
 */
fun replaceFields(data: ByteArray, replacements: Map<Int, Any>): ByteArray {
    val out = ByteArrayOutputStream()
    var pos = 0
    val replaced = mutableSetOf<Int>()
    for (parsed in protobufFields(data)) {
        out.write(data, pos, parsed.start - pos) // the gap before the field
        val replacement = replacements[parsed.number]
        if (replacement == null) {
            out.write(data, parsed.start, parsed.end - parsed.start)
        } else {
            out.write(data, parsed.start, parsed.keyEnd - parsed.start) // the key bytes stay as they are
            when (parsed.wire) {
                2 -> {
                    val bytes = replacement as ByteArray
                    out.write(encodeVarint(bytes.size.toLong()))
                    out.write(bytes)
                }
                0 -> out.write(encodeVarint((replacement as Number).toLong()))
                else -> throw IllegalArgumentException("replacement is only supported for varint and bytes")
            }
            replaced.add(parsed.number)
        }
        pos = parsed.end
    }
    out.write(data, pos, data.size - pos)
    val missing = replacements.keys - replaced
    if (missing.isNotEmpty()) throw IllegalArgumentException("missing fields: ${missing.sorted()}")
    return out.toByteArray()
}
