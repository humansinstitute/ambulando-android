package studio.otherstuff.ambulando.core.appdata

/** Constructor-only installation pins. Draft providers never enter the production defaults. */
data class InboxInstallation(
    val pairs: List<InboxProfiles.Pair> = InboxProfiles.supported,
    val sources: List<SourceSnapshots.Selection> = SourceSnapshots.approvedInstallations,
    /** Same source-card clock as Home/Deck (sample worlds supply their fixed clock). */
    val cardNow: () -> Long = System::currentTimeMillis,
)
