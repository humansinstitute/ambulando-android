# Android genuine-network inbox harness

`GenuineInboxNetworkTest` is opt-in Android instrumentation, compiled only into the test APK. Use the isolated `-PisolatedArtefactTest=true` debug package. It creates an ordinary native encrypted test identity through `IdentityService.createIdentity`, with separate Android Keystore aliases and no-backup storage. It never imports a key or modifies production login, settings, profile selection or provider defaults. Existing synthetic fixtures and golden vectors remain separate evidence.

The manager owns backend activation, exact actor grants and creation/readback of new private fixtures. An existing lab is not disposable. Do not run the network phases until the manager has explicitly granted the new public actor access to only the task-owned scope/channel/resources. Existing normal source projections can enumerate all records authorized to that actor; this harness does not replace backend ACLs or filter fabricated responses.

## Invocation contract

Select this test class explicitly with the Android instrumentation runner. Every argument below is an instrumentation argument (`-e name value`). Omitted opt-in phases skip the tests, so a default suite run is not acceptance evidence.

| Argument | Required value |
| --- | --- |
| `inboxPhase` | `enroll`, `observe`, `controls`, `queued`, `dismiss`, `unread`, `relaunch`, or `resurface` |
| `inboxRun` | Unique lowercase alphanumeric/hyphen run name, at most 64 characters; reuse for the same native identity and persistent store |
| `inboxOrigin` | Manager's exact HTTPS origin, without a path |
| `inboxWorkspace`, `inboxScope`, `inboxChannel` | Actual read-back UUIDs |
| `inboxTask`, `inboxFile` | Actual read-back task UUID; file UUID required only for file acceptance |
| `inboxActor` | Public npub returned by enrollment, never a secret |
| `inboxApp` | Actual registered application npub |
| `inboxProfile` | `2` (default baseline) or explicitly reviewed `3`; file acceptance requires `3` |
| `inboxTarget` | `task` or `file` |
| `inboxTitle` | Exact unique visible title of the selected fixture |
| `inboxPreviewText` | File controls only: exact synthetic text expected in the current visible preview |
| `inboxStorageObjects` | Comma-separated exact private storage-object UUIDs needed for preview; empty when none |
| `inboxWriteGrant` | Mutation phases only: exact `workspace:scope:channel:target:record` string, supplied after manager approval |
| `inboxDismissedActivity` | Resurface only: exact observed dismissal watermark from the earlier phase |

Only `inboxPhase` and `inboxRun` are needed for `enroll`. Enrollment is offline and reports `testActorNpub` through instrumentation status. The vault and trusted session remain native; no PIN, private key or authorization header is reported. Reusing a run resumes its trusted session and cannot replace an existing identity. If that session is unavailable, stop and coordinate a new actor/run rather than importing or extracting a key.

Network phases bind the run durably to the exact origin, application, actor, workspace, scope, channel and task. A later file phase separately binds the actual file ID; baseline task acceptance does not require a created file. Exact 2/2 can run first, then explicit 3/3 with the same native actor after manager activation. They first read the genuine app-specific backend `/me` with that native signer and require the actor and application to match. The production AppModel/runtime then owns discovery, store partitions, synchronization, source observations, private state planning and the durable queue. Baseline uses exact 2/2 and no source providers. Explicit reviewed draft 3/3/file-provider selection enters only through `AppSessionDependencies`; production remains exact 2/2 with an empty provider allowlist.

## Acceptance sequence

1. Compile both isolated debug APKs, install only on the task-owned device, and run `enroll`. Send only its public npub to the manager.
2. After the manager confirms activation, exact grants and actual IDs, run `observe` for each target. This reads real HTTPS responses and requires a visible Compose inbox card and matching runtime store principal.
3. Run `unread`, then `relaunch` in a separate instrumentation process to compare the durable private flags and viewed cursor with the native checkpoint. Both use the same run. The relaunch phase refuses mutations.
4. Run `controls` on a fresh actionable card. Compose owns Done, Undo, actual source read, Unread, activity recreation and the final actual source read that clears the override at the same cursor. The harness does not submit a handcrafted inbox command or change local flags directly.
5. Run `queued` for the same sequence with one genuine successful mutation response discarded at the transport boundary. The existing queue must retry the identical method, URL, selected profile and body, including the mutation ID. The server response is never fabricated. Each action waits for the canonical private state (`inboxLocal == false`) and an empty task-specific durable write queue before its checkpoint; request-start or optimistic UI changes alone do not establish success. Safe instrumentation receipts report method, actual status, mutation ID and body SHA-256 without request bodies or authorization material. This is deliberate response loss and requires the exact mutation grant.
6. Run `dismiss`, record the returned dismissal watermark, and stop. Only after native observation may the manager create the new file revision/comment or other approved source activity through supported APIs.
7. Run `resurface` in a new instrumentation process with the same run and exact prior watermark. It must show the card, retain the private dismissal and observe greater source activity. This exercises retained native vault/store across process launches. It does not alone prove every private flag survived a process death.

The transparent transport refuses other origins/workspaces, other task/file/channel/scope record routes, source mutations, and generic mutations outside the selected private inbox table/record. It learns an imported canonical row ID only from real query responses for the granted records. Snapshot POSTs must name the exact granted file. Storage reads require explicit object IDs. Real SSE uses the same request boundary. No authorization headers or request bodies are logged.

## Evidence and cleanup

Report enrollment, source compilation, synthetic fixture results and live acceptance separately. A compile or enrollment pass does not establish backend availability or successful UI mutation. An activity recreation is not a process-death test. Keep screenshots/log summaries and manager record/grant ledgers under verified ignored operational handoffs, never in reusable source docs.

Close task-owned runtimes, HTTP/SSE connections, emulator and disposable build trees after the evidence is retained. Preserve the enrolled native vault, queue and device while the manager still needs subsequent phases; record the device owner and cleanup deadline. Never delete an existing lab, shared cache, another worker's AVD or production app data. No release version is reserved by this harness; release signing and publication remain separate manager gates.
