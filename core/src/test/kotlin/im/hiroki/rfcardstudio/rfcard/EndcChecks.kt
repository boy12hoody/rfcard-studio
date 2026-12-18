package im.hiroki.rfcardstudio.rfcard

import org.junit.Assert.assertTrue

/**
 * The app leaves out a donor's EN-DC combos when its EN-DC step fails, and keeps the rest of the build. In a test only
 * a card without an EN-DC table ([RfCardEndc.NO_ENDC], [RfCardEndc.NO_DONOR_ENDC]) may be the reason: any other is one
 * of the step's own checks failing, or a card it could not read, and fails the test. The duplicate route row of card
 * 0600 with donor 0710 (OnePlus 15R) was found because such a check failed the build.
 */
internal fun assertNoFailedEndc(result: RfCardGenerator.Result) {
    val failed = result.summary?.endc?.skippedDonors.orEmpty()
        .filterValues { it != RfCardEndc.NO_ENDC && it != RfCardEndc.NO_DONOR_ENDC }
    assertTrue("EN-DC step failed: $failed", failed.isEmpty())
}

/** As [assertNoFailedEndc], for the NR-CA step: only a card without an NR-CA table may leave a donor out. */
internal fun assertNoFailedNrca(result: RfCardGenerator.Result) {
    val failed = result.summary?.nrca?.skippedDonors.orEmpty()
        .filterValues { it != RfCardNrca.NO_NRCA && it != RfCardNrca.NO_DONOR_NRCA }
    assertTrue("NR-CA step failed: $failed", failed.isEmpty())
}
