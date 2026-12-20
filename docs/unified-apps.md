# Android Apps migration and acceptance cases

| Legacy source | Expected outcome |
| --- | --- |
| StyledLists built-ins and optional Screening Room test route | Discovery only. Fresh accounts see an empty grid. |
| PersonalAgentLauncher | Ignore automatic cards. A manually entered HTTPS address remains editable. |
| personal_wapps | Read all states, including archived rows excluded by the old active query. Check owner, retain source identity, order and metadata. Review ambiguous provenance. |
| GenericApps File pins | Preserve the local bookmark and verified File host. Removing a listing never edits a File. |
| NappletRuntimeApps | Installation proves availability only. Require personal opt-in and current workspace authority to open. |
| PrivateSites installations and linked packages | Keep package, revision, browser profile and data. Do not call the old uninstall action on library removal. Installing adds a File card and leaves root alias cards in the shared library for other clients; Android hides an alias card while this workspace shows a File card for that alias. See [private-nsites.md](private-nsites.md). |

## Regression cases

Repeat import after restart and after a second device removes an entry. A removed reference stays removed. Review divergent customisations together. Exercise explicit thumbnail clear and inherited thumbnail separately. Change service and signer independently while a request is pending. Reject a mismatched response before rendering. Reopen the same account in another workspace and verify personal order survives while workspace actions require the original workspace.

Test a lost PUT response, a concurrent edit, offline restart, overflow and reconnect. Confirm the server receives ciphertext only. Exercise member, curator and revoked access against the same offer. Reject a changed catalogue, asset, commit or permission list before launch. Recheck installed data and signing certificate during an in-place production upgrade.

## Ownership and verification

The account catalogue stores the sealed base, pending edit and conflicting remote value in one SQLite row. Background work signs the exact private-record request with the unlocked account and checks the response binding before applying it. An uncertain write is reconciled by a full read and comparison of the authenticated operation and contents. A competing revision requires a user choice. Workspace credentials cannot replace the account signer.

Workspace discovery uses the existing org-data catalogue, with member read and admin write on the exact offer schema. The server enforces effective access. Publication of an offer is separate from adding a personal reference. Encrypted or unresolved workspaces cannot mutate offers.

The Marketplace catalogue is bundled with an independent SHA-256 pin. The initial catalogue is empty. Changing it requires review of the exact publisher, version, source commit, path, digest, capabilities and platform. Android accepts only unprivileged static HTML within 512 KiB and renders verified content as styled text. There is no browser or JavaScript bridge for these releases.

Run `./gradlew :core:test --tests '*Apps*Test'` for account, discovery and approval fixtures. Use `AppsHubFlowTest` on a disposable Android device for the native flow. This test uses the sample service. A production member account and a real Marketplace release require independent acceptance.

## Review and curation boundaries

Explicitly trusting a private NSite package is a personal choice: it adds or restores that File's card and records the listing as reviewed. Earlier private installations, link discovery and workspace runtime installation are insufficient evidence of a personal choice. Offer these sources for review. An existing tombstone prevents any automatic return. For conflicting listings, show the personal and previous versions together, with an explicit action to retain either. A local digest records each exact reviewed version in the account cache. A changed candidate requires a fresh decision. Choosing to leave a listing out does not write a personal reference.

Curators may share built-ins, shareable HTTPS links, approved Marketplace definitions and verified File or runtime definitions in their own workspace. Offers contain only the source definition. The editor's personal overrides stay private. Private packages, private aliases and owner-specific WApp identifiers have no verified transferable launch authority. Do not offer them to other workspace members. A user can separately add an ordinary shareable HTTPS link. A workspace offer never grants access or installs code.

## Managing installations

Manage apps includes unlisted, locally installed NSites and runtime Naplets in Active.
Open uses the current workspace host and its existing trust checks. Add to library
and Edit and add save a personal listing. Archive saves an archived listing.
Hide on this device records only a local review decision. The normal grid and reordering use
personal entries only. Merely viewing an installation never enrolls it.

A saved listing, including an archive or removal, takes precedence by source ID.
A previous decision to leave out that version also suppresses the installed card.
Add app still offers explicit re-addition. A discovered package link alone stays
in discovery until selected. Adding an installed NSite's root alias uses its File
identity when a single current installation matches.
