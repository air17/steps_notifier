package steps.notifer.app

import org.junit.Assert.assertEquals
import org.junit.Test

class ReminderTimingAccessTest {
    @Test fun olderAndroidDoesNotQuerySpecialAccess() {
        assertEquals(ReminderTimingAccess.NotRequired, reminderTimingAccess(30) { error("unexpected query") })
    }

    @Test fun accessReflectsCurrentGrantIncludingRevocation() {
        var granted = true
        assertEquals(ReminderTimingAccess.Allowed, reminderTimingAccess(31) { granted })
        granted = false
        assertEquals(ReminderTimingAccess.Denied, reminderTimingAccess(31) { granted })
    }

    @Test fun inaccessibleServiceIsNotReportedAsDeniedOrGranted() {
        assertEquals(ReminderTimingAccess.Unknown, reminderTimingAccess(35) { throw SecurityException() })
        assertEquals(ReminderTimingAccess.Unknown, reminderTimingAccess(35) { null })
    }
}
