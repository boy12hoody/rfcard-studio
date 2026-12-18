package im.hiroki.rfcardstudio.modem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticReportTest {
    /** Rows of the OnePlus 13's stamp.db as grep prints them (2026-12-18), out of order as the file has them. */
    private val rows = """
        179757599094220261218CPH2653_11.F.94_2940_20260914125914053700{"ModemEvent":"modem_failure","ModemReason":"fid:4058079021;cause:rfdevice_fem_data.cpp:637:[FEM] Autoport: tech 8, band 44, bw 3 has no matching settings","swVer":"CPH2653_11.F.94_2940_202609141259","IsScreenOn":"1"}
        179757245469020261218CPH2653_11.F.94_2940_20260914125913053700{"ModemEvent":"modem_failure","ModemReason":"fid:3146290497;cause:err_inject_crash.c:416:Crash injected via Diag","swVer":"CPH2653_11.F.94_2940_202609141259","IsScreenOn":"1"}
        179751122208520261217CPH2653_11.F.94_2940_20260914125920053700{"ModemEvent":"modem_failure","ModemReason":"fid:268873641;cause:rf_nr5g_scout_cfg.c:1287:Assertion (req_cfg_p->is_active == FALSE) failed. slot 0xe28c5688 already taken (phys_path_p 0xe3e99c98 rfm_dev 12) (see all args at RF\/RFA_COMMON qtrace)","swVer":"CPH2653_11.F.94_2940_202609141259","IsScreenOn":"1"}
        not a row
    """.trimIndent()

    @Test
    fun readsOplusRecordInOrderOfTime() {
        val past = DiagnosticReport.parseHistory(rows)
        assertEquals(listOf(1797511222085, 1797572454690, 1797575990942), past.map { it.at })
        assertEquals("rf_nr5g_scout_cfg.c:1287:Assertion (req_cfg_p->is_active == FALSE) failed. slot 0xe28c5688 already taken (phys_path_p 0xe3e99c98 rfm_dev 12) (see all args at RF/RFA_COMMON qtrace)", past[0].reason)
        assertTrue(past[1].injected)
        assertEquals("rfdevice_fem_data.cpp:637:[FEM] Autoport: tech 8, band 44, bw 3 has no matching settings", past[2].reason)
        assertEquals(emptyList<DiagnosticReport.Past>(), DiagnosticReport.parseHistory(""))
    }

    /** Bands and channels are kept, by slot and field; the cell's identity and what follows the slots are not. */
    @Test
    fun keepsBandsAndChannelsOnly() {
        val dump = listOf(
            "last known state:",
            "  Phone Id=0",
            "    mCallState=0",
            "    mServiceState={mVoiceRegState=0(IN_SERVICE), mChannelNumber=504990, mCellBandwidths=[100000], mOperatorAlphaLong=X, accessNetworkTechnology=NR, mCellIdentity=CellIdentityNr:{ mPci = 370 mTac = 12345 mNrArfcn = 504990 mBands = [41] mMcc = 460 mMnc = 00 mNci = 123456789}, nrState=NONE, isUsingCarrierAggregation=true}",
            "    mCellIdentity=CellIdentityNr:{ mPci = 370 mTac = 12345 mNrArfcn = 504990 mBands = [41] mNci = 123456789}",
            "  Phone Id=1",
            "    mServiceState={mVoiceRegState=1(OUT_OF_SERVICE), mChannelNumber=-1, mCellBandwidths=[]}",
            "  local logs:",
            "    mServiceState={mChannelNumber=1275, mCellBandwidths=[15000]}",
        ).joinToString("\n")
        assertEquals(
            listOf(
                "SIM slot 0",
                "  mServiceState: mChannelNumber=504990 mCellBandwidths=[100000] accessNetworkTechnology=NR mNrArfcn=504990 mBands=[41] nrState=NONE isUsingCarrierAggregation=true",
                "  mCellIdentity: mNrArfcn=504990 mBands=[41]",
                "SIM slot 1",
                "  mServiceState: mChannelNumber=-1 mCellBandwidths=[]",
            ),
            DiagnosticReport.parseRadio(dump),
        )
    }
}
