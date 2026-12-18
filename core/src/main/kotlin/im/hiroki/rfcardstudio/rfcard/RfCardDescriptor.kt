package im.hiroki.rfcardstudio.rfcard

/**
 * The fields of a route descriptor (RES field 6.1) in either of the two layouts the cards use. The layout is told by
 * the descriptor's size, so a descriptor read from any card can be asked without knowing which modem it came from.
 *
 * 12 bytes, every card up to SM8850 (MPSS.DE / MPSS.HI; qcom-rfcard-efs-override docs/findings.md):
 *
 * | Bytes | Meaning |
 * |---|---|
 * | 0–1 | band × 4, + 2 when the component carries UL |
 * | 2 | technology in bits 0–2 (2 LTE, 7 NR), RX layers in bits 3–7: 0x12 = LTE 2RX, 0x22 = LTE 4RX, 0x0f = NR 1RX (n1 next to n75 on myron's 1315 and 1316) |
 * | 3 | (DL carriers << 3) \| n |
 * | 4 | 0x10 set on contiguous NR carriers (their resources are lists in 5.65 / 5.66) |
 * | 6–7, 8–9 | UL and DL bandwidth, 100 kHz |
 * | 10, 11 | UL and DL bandwidth class (1 = A, 3 = C, 4 = D) |
 *
 * 10 bytes, SM8975 (OnePlus 16, MPSS.KI.1.0). Read off the stock cards of PYB110_16.0.x: every stock LTE CA and EN-DC
 * record of every card matches its route row with these fields (RfCardDescriptorTest), as the 12-byte ones do:
 *
 * | Bytes | Meaning |
 * |---|---|
 * | 0–1 | band × 4, + 2 when the component carries UL (bit 0 and bits 11+ are used only in tables 190–252, never read here) |
 * | 2 | RX layers in the low nibble (2 or 4); 0x10 on a component that carries UL; 0x80 on contiguous NR carriers |
 * | 3 | low two bits 2 on contiguous NR carriers, else 1 |
 * | 4–5, 6–7 | UL and DL bandwidth, 100 kHz |
 * | 8 | technology << 5 (2 LTE, 7 NR) \| UL bandwidth class |
 * | 9 | DL bandwidth class in the low bits |
 *
 * The two layouts never meet in one build: a donor whose descriptors are not the base card's size is refused.
 */
object RfDescriptor {

    /** The size of a descriptor in the layout of every card up to SM8850. */
    const val LEGACY_SIZE = 12

    /** The size of a descriptor on SM8975 (MPSS.KI). */
    const val KI_SIZE = 10

    val SIZES: Set<Int> = setOf(LEGACY_SIZE, KI_SIZE)

    private fun b(d: ByteArray, at: Int): Int = d[at].toInt() and 0xFF

    fun isKi(d: ByteArray): Boolean = d.size == KI_SIZE

    /** Bytes 0–1: band × 4 + direction. */
    fun code(d: ByteArray): Int = u16le(d, 0)

    fun band(d: ByteArray): Int = if (isKi(d)) (code(d) shr 2) and 0x1FF else code(d) / 4

    /** Direction code 2: the component that takes the UL path. */
    fun hasUl(d: ByteArray): Boolean = code(d) % 4 == 2

    /** 2 = LTE, 7 = NR. */
    fun tech(d: ByteArray): Int = if (isKi(d)) b(d, 8) shr 5 else b(d, 2) and 7

    /** RX layers: 2 or 4, on few components 1. */
    fun rxLayers(d: ByteArray): Int = if (isKi(d)) b(d, 2) and 0x0F else b(d, 2) shr 3

    /**
     * The MIMO byte the LTE route signature compares, in the 12-byte layout's terms (0x12 = 2RX, 0x22 = 4RX, technology
     * in the low nibble), so a component's signature reads the same from either layout.
     */
    fun mimo(d: ByteArray): Int = if (isKi(d)) ((rxLayers(d) / 2) shl 4) or tech(d) else b(d, 2)

    fun ulBandwidth(d: ByteArray): Int = u16le(d, if (isKi(d)) 4 else 6)

    fun dlBandwidth(d: ByteArray): Int = u16le(d, if (isKi(d)) 6 else 8)

    /** The DL bandwidth class (1 = A, 3 = C, 4 = D). */
    fun dlClass(d: ByteArray): Int = if (isKi(d)) b(d, 9) and 0x0F else b(d, 11)

    /** Contiguous NR carriers: their resource is a list of 5.61 entries in 5.65 / 5.66, not one entry. */
    fun contiguousNr(d: ByteArray): Boolean =
        tech(d) == RfCardEndc.NR_TECH && if (isKi(d)) (b(d, 3) and 3) == 2 else (b(d, 4) and 0x10) != 0

    /** The descriptor at 2RX: its 4RX twin with only the RX layers changed (lowered MIMO). */
    fun atTwoLayers(d: ByteArray): ByteArray = d.copyOf().also {
        it[2] = if (isKi(d)) ((b(d, 2) and 0xF0) or 2).toByte() else 0x12
    }
}
