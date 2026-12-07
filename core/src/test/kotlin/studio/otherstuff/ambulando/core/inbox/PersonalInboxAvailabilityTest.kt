package studio.otherstuff.ambulando.core.inbox

import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.AmbulandoCorePackage

/** The Inbox says what is actually missing; a typed workspace, an unapproved update and an unknown schema are different next steps. */
class PersonalInboxAvailabilityTest {
    private val bundled = AmbulandoCorePackage.bundled()
    private val fresh = bundled.profiles.single { it.installFrom.orEmpty().any { b -> b.version == 0L } }
    private val upgrade = bundled.profiles.single { it.installFrom.orEmpty().any { b -> b.version == 1L } }
    private val releasedBase = upgrade.installFrom!!.single()

    private fun classify(version: Long?, sha: String?, pinned: Boolean = true, current: Boolean = true, owner: Boolean = true) =
        PersonalInboxAvailability.classify(version, sha, pinned, current, owner, bundled)

    @Test fun typedWorkspaceHasNoCoreEvidenceAndNoPinnedBackend() {
        val r = classify(null, null, pinned = false)
        assertSame(PersonalInboxAvailability.TypedWorkspace, r)
        assertTrue(r.notice!!.contains("manager approves"))
    }

    @Test fun everyBundledProfileIsAvailable() {
        assertSame(PersonalInboxAvailability.Available, classify(fresh.version, fresh.sha256))
        assertSame(PersonalInboxAvailability.Available, classify(upgrade.version, upgrade.sha256))
        assertNull(PersonalInboxAvailability.Available.notice)
    }

    @Test fun releasedSixtyTableSchemaNeedsOwnerApprovalNotAGenericMessage() {
        val owner = classify(releasedBase.version, releasedBase.sha256) as PersonalInboxAvailability.SchemaUpdateNeeded
        assertTrue(owner.viewerIsOwner); assertTrue(owner.notice.contains("Review it in connection setup"))
        val member = classify(releasedBase.version, releasedBase.sha256, owner = false) as PersonalInboxAvailability.SchemaUpdateNeeded
        assertFalse(member.viewerIsOwner); assertTrue(member.notice.contains("owner must approve"))
    }

    @Test fun unknownSchemaIsAnAppUpdateNotAnApproval() {
        assertTrue(classify(99, "f".repeat(64)) is PersonalInboxAvailability.AppUpdateNeeded)
        assertTrue(classify(1, "e".repeat(64)) is PersonalInboxAvailability.AppUpdateNeeded)
    }

    @Test fun partialOrChangedConnectionEvidenceIsUnverified() {
        assertSame(PersonalInboxAvailability.ConnectionUnverified, classify(1, fresh.sha256, pinned = false))
        assertSame(PersonalInboxAvailability.ConnectionUnverified, classify(1, null))
        assertSame(PersonalInboxAvailability.ConnectionUnverified, classify(fresh.version, fresh.sha256, current = false))
    }
}
