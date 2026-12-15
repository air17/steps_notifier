package steps.notifer.app

internal enum class OpeningStep {
    Notifications, WaitNotifications, Exact, WaitExact, Health, CheckingHealth, WaitHealth, Done, WaitManualExact
}

// ActivityResultRegistry restores external requests; an in-process HC query must be restarted.
internal fun restoredOpeningStep(saved: String?): OpeningStep = when (val step = OpeningStep.entries.find { it.name == saved }) {
    null -> OpeningStep.Notifications
    OpeningStep.CheckingHealth -> OpeningStep.Health
    else -> step
}

internal fun shouldOfferExact(access: ReminderTimingAccess, previouslyOffered: Boolean) =
    access == ReminderTimingAccess.Denied && !previouslyOffered
