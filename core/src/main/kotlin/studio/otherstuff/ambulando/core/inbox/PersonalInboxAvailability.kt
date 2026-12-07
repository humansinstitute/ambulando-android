package studio.otherstuff.ambulando.core.inbox

import studio.otherstuff.ambulando.core.appdata.AppSchemaInstallationStatus
import studio.otherstuff.ambulando.core.appdata.CoreAppPackage
import studio.otherstuff.ambulando.core.appdata.CoreAppResolution

/**
 * Why a workspace can or cannot sync the Personal Inbox. Captures are always stored locally; this only says what the
 * server side is missing, so the user is told the real next step instead of one generic sentence.
 */
sealed interface PersonalInboxAvailability {
    val notice: String?

    data object Available : PersonalInboxAvailability { override val notice: String? = null }

    /** A standard (typed) NStack workspace: it holds no Ambulando app-data installation, so there is nothing to upgrade in place. */
    data object TypedWorkspace : PersonalInboxAvailability {
        override val notice = "This workspace is on a standard NStack, which cannot hold the Inbox. " +
            "Add a workspace on an NStack with Ambulando app data to sync it; your captures stay saved on this phone."
    }

    /** A generic workspace whose connection evidence is missing or no longer matches this identity. */
    data object ConnectionUnverified : PersonalInboxAvailability {
        override val notice = "This workspace's NStack connection needs to be verified again before the Inbox can sync. " +
            "Your captures stay saved on this phone."
    }

    /** The installed Ambulando schema is older than the Inbox; the workspace owner reviews and approves the update. */
    data class SchemaUpdateNeeded(val installedVersion: Long, val viewerIsOwner: Boolean) : PersonalInboxAvailability {
        override val notice = if (viewerIsOwner)
            "The Inbox needs an Ambulando schema update (installed v$installedVersion). Review it in connection setup; your captures stay saved on this phone."
        else
            "The Inbox needs an Ambulando schema update (installed v$installedVersion) that the workspace owner must approve. Your captures stay saved on this phone."
    }

    /** The workspace has a schema this build cannot use or upgrade (newer, or an unrecognised older manifest). */
    data class AppUpdateNeeded(val installedVersion: Long) : PersonalInboxAvailability {
        override val notice = "This workspace's Ambulando schema (v$installedVersion) is not one this app version can use or upgrade. Update the app to sync the Inbox; your captures stay saved on this phone."
    }

    companion object {
        /**
         * @param evidenceVersion/[evidenceSha256] the locally verified installation evidence, null for a typed workspace
         * @param backendPinned whether the NStack service identity is pinned for this connection
         * @param connectionCurrent whether the signer, origin and service identity still match that evidence
         * @param bundled the Ambulando package this build ships
         */
        fun classify(
            evidenceVersion: Long?,
            evidenceSha256: String?,
            backendPinned: Boolean,
            connectionCurrent: Boolean,
            viewerIsOwner: Boolean,
            bundled: CoreAppPackage,
        ): PersonalInboxAvailability {
            if (evidenceVersion == null && evidenceSha256 == null && !backendPinned) return TypedWorkspace
            if (evidenceVersion == null || evidenceSha256 == null || !backendPinned || !connectionCurrent) return ConnectionUnverified
            return when (bundled.resolve(AppSchemaInstallationStatus(true, evidenceVersion, evidenceSha256))) {
                is CoreAppResolution.Current -> Available
                is CoreAppResolution.Install -> SchemaUpdateNeeded(evidenceVersion, viewerIsOwner)
                is CoreAppResolution.Unsupported -> AppUpdateNeeded(evidenceVersion)
            }
        }
    }
}
