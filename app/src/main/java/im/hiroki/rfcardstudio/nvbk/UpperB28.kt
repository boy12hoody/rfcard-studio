package im.hiroki.rfcardstudio.nvbk

import im.hiroki.rfcardstudio.rfcard.putU32le
import im.hiroki.rfcardstudio.rfcard.u32le

/**
 * Band 28's upper half (28B, downlink 773-803 MHz) as a secondary carrier only. On the China OnePlus 13 it cannot transmit
 * (2026-12-17): a phone that camps on a channel there has signal bars and no service, while the same channel carries data
 * as a secondary carrier under another band. The modem has a list for this,
 * `blacklist_freq_list`: cell selection passes over the LTE channels in it, and secondary carriers are not affected
 * (qcom-rfcard-efs-override docs/findings.md). It holds downlink EARFCNs as 32-bit numbers, without a header, and is
 * read when the modem starts. Each SIM slot has a file of its own, and both get the same list: the phone cannot transmit
 * on these channels for any operator, and so a SIM can change slots, or an eSIM its operator, with nothing to redo.
 *
 * Only channels of the upper half are this app's: others found in a file are kept.
 */
object UpperB28 {
    private const val PATH = "/nv/item_files/modem/lte/rrc/efs/blacklist_freq_list"
    val SLOTS = 0..1

    /** Centre channels that lie in the upper half: from 773 MHz plus half of the narrowest carrier (3 MHz) up. */
    val CHANNELS = 9375..9659

    /** What the helper takes (CHANNELS_MAX), with room for entries that were there before. */
    const val MAX = 8

    /**
     * The upper-half channels known by country (MCC), from the band plan: Taiwan Mobile's 9560 (783-803 MHz). Far
     * EasTone's 9435 (778-783 MHz) is not in it: the app's cmn keeps that one on the lower half's parts, which transmit.
     */
    private val KNOWN = mapOf("466" to listOf(9560))

    fun path(slot: Int) = if (slot == 0) PATH else PATH + "_Subscription01"

    /** What is known for the countries of the SIMs, from `gsm.sim.operator.numeric` ("46692,46601"). */
    fun known(operators: String?): List<Int> = operators.orEmpty().split(',').map { it.trim().take(3) }.distinct().flatMap { KNOWN[it].orEmpty() }.sorted()

    /** The channels typed in: separated by anything but digits. Null when one is not in the upper half, or too many. */
    fun parse(text: String): List<Int>? {
        val numbers = text.split(Regex("[^0-9]+")).filter { it.isNotEmpty() }.map { it.toIntOrNull() ?: return null }.distinct().sorted()
        return numbers.takeIf { it.size <= MAX && it.all(CHANNELS::contains) }
    }

    fun text(channels: List<Int>) = channels.joinToString()

    /** The channels in a file; none when it is not there. */
    fun read(data: ByteArray?): List<Int> {
        if (data == null) return emptyList()
        if (data.size % 4 != 0) throw IllegalArgumentException("blacklist_freq_list has ${data.size} bytes")
        return List(data.size / 4) { u32le(data, 4 * it).toInt() }
    }

    /** The file with [wanted] for the upper half and everything else it held; null when nothing is left to list. */
    fun merge(now: ByteArray?, wanted: List<Int>): ByteArray? {
        val channels = read(now).filter { it !in CHANNELS } + wanted
        if (channels.isEmpty()) return null
        return ByteArray(4 * channels.size).also { out -> channels.forEachIndexed { i, channel -> putU32le(out, 4 * i, channel.toLong()) } }
    }

    /**
     * The channels to keep off, and those each slot's file has. With [main] they are left out of the files, so the phone
     * may camp on them: for trying a cell whose uplink the phone can reach.
     */
    data class Channels(val wanted: List<Int>, val inPlace: Map<Int, List<Int>>, val main: Boolean = false) {
        /** What the files are to hold. */
        val listed get() = if (main) emptyList() else wanted
        val written get() = SLOTS.all { inPlace[it].orEmpty().toSet() == listed.toSet() }
    }

    fun channels(wanted: List<Int>, files: Map<Int, ByteArray?>, main: Boolean = false) =
        Channels(wanted, files.mapValues { (_, data) -> read(data).filter(CHANNELS::contains) }, main)
}
