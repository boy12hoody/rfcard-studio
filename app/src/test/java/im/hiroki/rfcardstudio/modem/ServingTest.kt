package im.hiroki.rfcardstudio.modem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServingTest {

    private fun slot(id: Int, data: String, carriers: String = "{mConnectionStatus=PrimaryServing,mCellBandwidthDownlinkKhz=100000,mCellBandwidthUplinkKhz=0,mNetworkType=UNKNOWN,mPhysicalCellId=370,mBand=0}") = """
        |  Phone Id=$id
        |    mCallState=0
        |    mServiceState={mVoiceRegState=0(IN_SERVICE), mNetworkRegistrationInfos=[NetworkRegistrationInfo{ domain=PS transportType=WLAN registrationState=HOME accessNetworkTechnology=IWLAN cellIdentity=null}, NetworkRegistrationInfo{ domain=CS transportType=WWAN registrationState=HOME accessNetworkTechnology=LTE cellIdentity=CellIdentityLte:{ mCi=1*** mPci=7 mEarfcn=1750 mBands=[3] mBandwidth=20000}}, NetworkRegistrationInfo{ domain=PS transportType=WWAN $data isUsingCarrierAggregation = true}], mNrFrequencyRange=0}
        |    mPhysicalChannelConfigs=[$carriers]
        |    mVoiceActivationState=1
    """.trimMargin()

    private val nr41 = "registrationState=HOME networkRegistrationState=HOME accessNetworkTechnology=NR cellIdentity=CellIdentityNr:{ mPci = 370 mTac = 1*** mNrArfcn = 504990 mBands = [41] mMcc = 460}"
    private val lte3 = "registrationState=ROAMING accessNetworkTechnology=LTE cellIdentity=CellIdentityLte:{ mCi=1*** mPci=7 mEarfcn=1750 mBands=[3] mBandwidth=20000}"
    private val searching = "registrationState=NOT_REG_SEARCHING accessNetworkTechnology=UNKNOWN cellIdentity=null"

    @Test
    fun eachSimIsWhatItsDataIsRegisteredOn() {
        val now = Serving.parse("header\n" + slot(0, nr41) + "\n" + slot(1, lte3) + "\n  mPreciseCallState=x\n")
        assertEquals(mapOf(0 to "NR 41", 1 to "LTE 3"), now.serving)
        assertEquals(mapOf(0 to ""), Serving.parse(slot(0, searching)).serving)
        assertTrue(Serving.parse("no slots here").serving.isEmpty())
    }

    @Test
    fun theCarriersAreTheirRoleAndBandwidthWithoutACellIdentity() {
        val two = "{mConnectionStatus=PrimaryServing,mCellBandwidthDownlinkKhz=100000,mPhysicalCellId=370,mBand=0}, {mConnectionStatus=SecondaryServing,mCellBandwidthDownlinkKhz=60000,mPhysicalCellId=371,mBand=0}"
        val now = Serving.parse(slot(0, nr41, two) + "\n" + slot(1, lte3, ""))
        assertEquals(listOf("SIM 1: PrimaryServing 100000 kHz, SecondaryServing 60000 kHz; aggregating true", "SIM 2: none shown; aggregating true"), now.carriers)
        assertFalse(now.carriers.any { "370" in it || "371" in it })
    }
}
