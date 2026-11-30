package steps.notifer.app

import androidx.work.WorkInfo.State
import kotlin.test.Test
import kotlin.test.assertEquals

class ReminderRepairTest {
    private val now = 10_000_000L
    private val overdue = now - 3_600_000L
    private fun decision(state: State?, due: Long = overdue, eligible: Long = overdue,
                         attempt: Int = 0, generation: Int = 0) =
        CheckRepair.decide(state, now, due, eligible, attempt, generation)

    @Test fun missingFailedOrCancelledLeafIsRestoredAtItsOriginalDeadline() {
        for (state in listOf(null, State.FAILED, State.CANCELLED)) {
            assertEquals(CheckRepair.ENQUEUE_DUE, decision(state))
            assertEquals(CheckRepair.ENQUEUE_FUTURE, decision(state, due = now + 1))
        }
    }

    @Test fun completedLeafDoesNotRestartMetGoalAndActiveReadIsNotCancelled() {
        assertEquals(CheckRepair.COMPLETED, decision(State.SUCCEEDED))
        assertEquals(CheckRepair.KEEP_DUE, decision(State.RUNNING))
        assertEquals(CheckRepair.KEEP_DUE, decision(State.BLOCKED))
    }

    @Test fun heartbeatAndLaunchDoNotReplaceHealthyOrPreviouslyNudgedWork() {
        assertEquals(CheckRepair.KEEP, decision(State.ENQUEUED, due = now + 1))
        assertEquals(CheckRepair.KEEP_DUE, decision(State.ENQUEUED, eligible = now - 1))
        assertEquals(CheckRepair.NUDGE, decision(State.ENQUEUED))
        assertEquals(CheckRepair.KEEP_DUE, decision(State.ENQUEUED, generation = 1))
        assertEquals(CheckRepair.KEEP_DUE, decision(State.ENQUEUED, attempt = 1))
    }
}
