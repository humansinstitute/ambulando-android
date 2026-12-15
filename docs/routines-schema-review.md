# Android Routines schema approval

The typed workspace route is **Manage workspace → NStack Schema**. The owner prompt opens review only. An unlocked owner or administrator can confirm, subject to NStack enforcing workspace.manage. Schema approval grants no permission to run a Routine.

## Release boundary

Keep `RoutinesSchema.bundled` empty until authorized inventory establishes the approved head and every staged version in the intended origin, signer, workspace and app. Check deployment support separately. Follow snapshot pagination to completion and stop on drift, conflicting stages or unknown lineage. A missing inventory route blocks activation.

Review the full canonical manifest, the immediate base, both independent SHA-256 pins and the channel permission summary together. The package checks table preservation, verb aliases and legacy read compatibility. A different intervening release needs its own review. Never infer a production version from the offline fixture.

Before shipping a pin, review the generic read 2, typed Inbox 3 and Chief of Staff 5 projections against both storage identities. Extend their exact allowlists together and verify bindings, receipt rejection for unsafe read 4 and durable offline replay. The signing package alone does not admit storage for consumers. Keep Core installation and provider drafts separate. Verify the higher production APK, durable certificate and Zapstore availability before inviting workspace approval.

## Confirmation and retry

Headerless capabilities can select legacy read 1. Use the storage identity to select the exact reviewed profile with the manifest version header. Require verified readiness and active bindings. For a single reviewed edge, the full staged inventory must be empty or contain only that exact target. Any continuation already proves unexpected work.

Stage the full manifest over the exact base if absent. Recheck the base and snapshot before approval. NIP-98 covers the exact request URL, method and body bytes. The approval body contains both `manifest_version` and `manifest_sha256`. Verify the returned identity and approved flag and read the installed profile back.

After an uncertain reply, explicit confirmation starts with fresh reads. An already verified installation needs no write. A matching stage needs only the same digest-bound approval. Never queue a schema approval, replay it automatically or fall back to version-only approval. Existing Inbox and Chief of Staff reviews keep their legacy wire format.
