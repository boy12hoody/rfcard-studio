package com.efira.app.modem.qc.rfcard

import java.io.IOException

/**
 * Writes or removes the EFS override of an RF card: `/rfc/<card>_0_res.dat` and `/rfc/<card>_0_cmn.dat`, both in
 * the EFS layout ([RfCardMbn.toEfs]). The modem reads the override only when both files are there (qcom-rfcard-efs-
 * override docs/findings.md §2: res alone was ignored), so a pair is written whole or not left behind: a failed
 * write or a read-back that differs removes what was written.
 */
class RfCardOverride(private val files: Files) {

    /** The modem file system as the override needs it (the app's EFS editor). */
    interface Files {
        suspend fun write(path: String, content: ByteArray)
        /** Up to [max] bytes of [path]; null when there is no such file. */
        suspend fun read(path: String, max: Int): ByteArray?
        suspend fun remove(path: String)
    }

    /**
     * Writes [res] then [cmn] for [card] and reads both back. Throws [IOException] when a write fails or a file reads
     * back different; what was written is removed first (best effort; the removal's own failure is added).
     */
    suspend fun write(card: String, res: ByteArray, cmn: ByteArray) {
        val pair = listOf(RfCardPhone.resPath(card) to res, RfCardPhone.cmnPath(card) to cmn)
        val written = mutableListOf<String>()
        try {
            for ((path, content) in pair) {
                written += path
                files.write(path, content)
            }
            for ((path, content) in pair) {
                val back = files.read(path, content.size + 1)
                    ?: throw IOException("$path is not there after the write")
                if (!back.contentEquals(content)) {
                    throw IOException("$path reads back different (${back.size} B, wrote ${content.size} B)")
                }
            }
        } catch (failure: Exception) {
            val leftovers = written.mapNotNull { path -> runCatching { files.remove(path) }.exceptionOrNull()?.let { path } }
            val note = if (leftovers.isEmpty()) "; nothing was left written" else "; could not remove ${leftovers.joinToString()}"
            throw IOException((failure.message ?: failure.javaClass.simpleName) + note, failure)
        }
    }

    /** Removes both files of [card]'s override; a file that is not there is fine. */
    suspend fun remove(card: String) {
        files.remove(RfCardPhone.resPath(card))
        files.remove(RfCardPhone.cmnPath(card))
    }
}
