package studio.otherstuff.ambulando.core.appdata

/** Constructor-only installation pins. */
data class InboxInstallation(
    val pairs: List<InboxProfiles.Pair> = InboxProfiles.supported,
    /** Same source-card clock as Home/Deck (sample worlds supply their fixed clock). */
    val cardNow: () -> Long = System::currentTimeMillis,
)
