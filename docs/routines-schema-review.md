# Android Routines schema approval

The typed workspace route is **Manage workspace → NStack Schema**. The owner prompt opens review only. An unlocked owner or administrator can confirm, subject to NStack enforcing workspace.manage. Schema approval grants no permission to run a Routine.

## Routine versions and device assignment

The v6 schema checksum stays unchanged. The schema prompt is for workspace installation only. Human and agent authors save versions under the existing channel permissions. A verified `proposed` edition, including a previously pending one, is available for explicit assignment. Drafts remain editable. Android preserves historical decisions and grants and writes neither table.

The execution service must support direct assignments for Ambulando v6 before rollout. Each explicit assignment signs the existing `routine_decisions` family and `routine_id` subject, the enrolled binding and edition digest, a fresh UUID for `decision_id` and the version UUID for `grant_id`. These pins identify an assignment. They confer no permissions. NStack checks the signer, channel authority and binding. A denied request remains denied.

New scheduled Routines start paused. A same-channel edit checks the parent revision and leaves its state unchanged. Saving, refreshing and upgrading never assign a device or enable a schedule. Android uses the inspected assignment and scheduled history for that assignment as evidence of past execution. Only the Mac knows its current local schedule setting.

Pause and resume update the parent state without changing the assignment. Delete sends one batch update to archive the parent at the displayed revision. NStack checks write permission and the revision. On conflict, refresh and obtain a new confirmation. Never retry against a newer revision automatically. The archived parent prevents new claims, while leaving the execution head alone lets claimed work finish. Historical editions, runs and chat remain intact. Discard draft removes only the local builder copy.

## Release boundary

Keep `RoutinesSchema.bundled` empty until authorized inventory establishes the approved head and every staged version in the intended origin, signer, workspace and app. Check deployment support separately. Follow snapshot pagination to completion and stop on drift, conflicting stages or unknown lineage. A missing inventory route blocks activation.

Review the full canonical manifest, the immediate base, both independent SHA-256 pins and the channel permission summary together. The package checks table preservation, verb aliases and legacy read compatibility. A different intervening release needs its own review. Never infer a production version from the offline fixture.

Before shipping a pin, review the generic read 2, typed Inbox 3 and Chief of Staff 5 projections against both storage identities. Extend their exact allowlists together and verify bindings, receipt rejection for unsafe read 4 and durable offline replay. The signing package alone does not admit storage for consumers. Keep Core installation and provider drafts separate. Verify the higher production APK, durable certificate and Zapstore availability before inviting workspace approval.

## Confirmation and retry

Headerless capabilities can select legacy read 1. Use the storage identity to select the exact reviewed profile with the manifest version header. Require verified readiness and active bindings. For a single reviewed edge, the full staged inventory must be empty or contain only that exact target. Any continuation already proves unexpected work.

Stage the full manifest over the exact base if absent. Recheck the base and snapshot before approval. NIP-98 covers the exact request URL, method and body bytes. The approval body contains both `manifest_version` and `manifest_sha256`. Verify the returned identity and approved flag and read the installed profile back.

Approval authorizes only the reviewed version and checksum. The final inventory read cannot lock out a concurrent append. An independent stage added between that read and approval remains pending for separate review. A historical approval receipt cannot establish the active head. Confirm the exact target and verified bindings through capabilities. Report a newer active version as superseding the review and the verified base as still pending. A same-version checksum mismatch blocks confirmation.

After an uncertain reply, explicit confirmation starts with fresh reads. An already verified installation needs no write. A matching stage needs only the same digest-bound approval. Never queue a schema approval, replay it automatically or fall back to version-only approval. Existing Inbox and Chief of Staff reviews keep their legacy wire format.

## Inventory interoperability

The snapshot input is the compact JSON array `[workspace, app, approved_head, all_head, [latest_checksum, approved_checksum]]` for an installed base. Use the normalized workspace UUID. Tower selects the two heads with `UNION ALL` in descending version order. When the heads coincide, **both entries remain**. The staged rows themselves are ascending. Observed snapshot drift before signing invalidates the review even when the visible row still matches.

The test resource `staged-manifests.json` contains three responses from Tower’s `stagedManifests` on disposable PostgreSQL. To reproduce them, use the synthetic workspace and application in `NStackSchemaTest`, insert its approved bundled base into the isolated manifest ledger, then append its synthetic target and a copy with the version incremented again. Compute each checksum with Tower’s manifest digest and query `status=staged` after each insertion. This exercises inventory serialization only. The synthetic table is intentionally incomplete and supplies no publishable schema.

## Correction recovery

A correction uses the cohort the user saw. The workspace store keeps the signed request inputs before sending, including the original channel, profile, mutation ID and exact body. A manual retry rechecks the session and reads the row under that profile. Only an exact live row resolves the attempt. A successful readback replaces the saved body with a local digest. Keep conflicting attempts pending. Never transfer a pending correction to another channel or upgrade a version 4 attempt to version 5.

The cohort cache carries the verified read version and checksum separately from the storage version and checksum. Old caches can display rows but require a refresh before creating a correction. Format 2 freezes both pairs locally. A reviewed additive storage upgrade can admit the original read pair without changing the saved request. The server receipt alone establishes neither the original profile nor the current row.

Older attempts duplicated the read pin in the storage fields. They can settle only through exact live row verification. If the row is absent or differs, preserve the original record without resending it or assigning the current storage identity.

## Context, history and delivery

Select Scope, then a writable Channel. Changing scope clears the channel. The immutable manual trigger configuration carries `scope_id`, `channel_id`, `post_to_chat` and `output_step_id`. Scheduled delivery defaults on. Select a terminal step for parallel branches. The assigned Mac starts Test Run and asks separately whether to post the result. Android has no remote manual execution authority.

Moving requires server support for an atomic parent container change and new edition. Explicitly cancel any existing assignment first. Cancellation takes effect independently even if the move later fails. Saving rechecks the source revision and assignment head. The server must recheck both channels, reject live leases and preserve previous editions and history under the original channel permissions. The moved Routine keeps its ID, starts paused and needs a new assignment.

The Mac and execution service own completion and idempotent message delivery. The message contains up to 8,000 UTF-8 bytes. Android uses `metadata.routine_run` with workspace, scope, channel, routine, version and run IDs. The run ID identifies the occurrence. See Run opens that exact result, including per-step inputs, outputs, times and errors when recorded. A missing run never selects the latest one. Android does not repost results or dispatch generated mentions.
