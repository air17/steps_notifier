package steps.notifer.app

import org.junit.Assert.*
import org.junit.Test
import steps.notifer.app.OpeningStep.*

class OpeningPermissionsTest {
    @Test fun exactOfferRequiresConfirmedDenialAndNoPreviousOffer() {
        for (access in ReminderTimingAccess.entries) for (offered in listOf(false, true)) {
            assertEquals(access == ReminderTimingAccess.Denied && !offered, shouldOfferExact(access, offered))
        }
    }

    @Test fun recreationWaitsForOutstandingResultsButRestartsInterruptedHealthProbe() {
        for (step in OpeningStep.entries) assertEquals(
            if (step == CheckingHealth) Health else step, restoredOpeningStep(step.name))
        assertEquals(Notifications, restoredOpeningStep(null))
    }
}
