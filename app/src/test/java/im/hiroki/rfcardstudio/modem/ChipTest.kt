package im.hiroki.rfcardstudio.modem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChipTest {
    @Test
    fun qualcommGoesOn() {
        // OnePlus 13: ro.soc.manufacturer QTI, ro.board.platform sun.
        assertNull(Chip.otherMaker("QTI", "sun"))
        assertNull(Chip.otherMaker("Qualcomm", "kalama"))
        // A Samsung phone with a Snapdragon names Qualcomm, not Samsung.
        assertNull(Chip.otherMaker("QTI", "pineapple"))
    }

    @Test
    fun anUnknownChipGoesOnToTheModem() {
        assertNull(Chip.otherMaker("", ""))
        assertNull(Chip.otherMaker("unknown", "taro"))
    }

    @Test
    fun otherMakersStop() {
        // OnePlus Ace 6 Ultra (PMB110): Dimensity 9500, whose baseband version reads M_V3_P10.
        assertEquals("MediaTek", Chip.otherMaker("Mediatek", "mt6993"))
        assertEquals("MediaTek", Chip.otherMaker("", "mt6989"))
        assertEquals("Samsung Exynos", Chip.otherMaker("Samsung", "s5e9945"))
        assertEquals("Google Tensor", Chip.otherMaker("Google", "zumapro"))
        assertEquals("Unisoc", Chip.otherMaker("Spreadtrum", "ums9230"))
    }
}
