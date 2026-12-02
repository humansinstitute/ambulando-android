# Generic inbox activation gate

The native source integration and signed synthetic device fixtures do not establish production availability. Production supports exactly two profile-2 read pairs: storage 2, and the additive storage 3 (digest `835d0fa7…adbc`). Read profile 3 is not admitted and the source-provider allowlist is empty. File cards remain visible with their personal controls held until an approved complete source capture is fresh. Existing authorized task, thread and document source reads remain independent.

## Exact source change after approval

The activation change has two code locations. Do not apply it from a draft catalogue, a source checkout, or a successful synthetic fixture:

1. `InboxProfiles.kt`: the exact 2/3 pair (profile-2 read, storage 3) and the existing 2/2 pair are already approved, so frozen profile-2 attempts and new profile-2 writes survive the additive storage change with the same bytes, mutation IDs and `2` header. Activation adds only the approved read-profile-3 identity and a 3/3 pair, preferred for new discovery to expose the source alias. Never route a header-3 read to profile 2. The selected read profile remains part of each durable attempt.
2. `SourceSnapshots.kt`: replace the empty `approvedInstallations` only with the reviewed file selection below. The current Android integration uses `file_revisions`; it does not need to admit the unused document provider. No route flag, user setting, intent, typed-inbox fallback or additional network owner is needed.

Current reviewed draft identities, still **unapproved**, are:

| Identity | Value |
| --- | --- |
| Profile 3 SHA-256 | `835d0fa72e64f168213251594d6dfe12c0a6b0e94b7f4a9290cda34617adadbc` |
| File manifest alias | `file_revisions` |
| File provider | `ambulando-file-revisions`, version `1` |
| Provider SHA-256 | `04e5accc75afd9e7fcf88a8277ef3a3f97e0a2f5f0fc482d8f4e857c2d663b19` |
| Existing profile 2 SHA-256 | `a1372dc90a9ed00d504ca2f10c523891851beab08f3e412bf9bdfad08464c2bf` |

Re-read the approved production selection and catalogue before changing those constants. Any identity difference needs review; do not update checksums merely to make negotiation succeed. Both actor-private state bindings must still verify active, actor-keyed and owner-only. Source authorization is checked independently and private state never grants source access.

## Required evidence and delivery

Keep source, local fixture and real live results separate. A live gate needs the approved installed profile/provider, signed native requests through the normal workspace boundary, complete retained source captures, and real member workflows. Synthetic Compose checks use an ephemeral identity and an isolated package; onboarding-only upgrades prove neither authenticated inbox behavior nor source access. Preserve the approved old/new client matrix across web and native clients.

A held or uncertain queued command retains its original bytes, method, path, profile and mutation ID. Freshness recovery must not silently rewrite it. New or rebased plans need a fresh source observation, retain the original activity and inbox token, and use a new mutation ID only after explicit CAS rejection. Hint, reconnect, cold-start, expiry and access-loss holds must preserve neutral cards and pending private state; a file hold must leave task/thread/document controls available.

After the manager lifts the live and release gates, recheck the actual public version floor, choose a higher version code, and use the existing durable Android certificate. Native AP Vault/Zapstore delivery remains its own authorized workflow, followed by exact relay/catalogue and actual store-mediated upgrade checks. A GitHub asset, signed APK or onboarding launch alone is not that acceptance.
