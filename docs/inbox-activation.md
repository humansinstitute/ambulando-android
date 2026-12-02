# Generic inbox activation boundary

Production supports exactly the approved profile-2 read (digest `a1372dc9…c2bf`) against storage 2 or the additive storage 3 (digest `835d0fa7…adbc`). Any other read or storage identity, checksum drift, or a missing actor-private binding holds the feature: pending requests are preserved and the app never falls back to the typed inbox routes.

Task, thread, document and file cards share one path. The authorized source projection supplies activity, scope and channel (a file's activity is its record `row_version`); the actor-private `resource_view_states` / `file_resource_view_states` rows supply dismiss, unread and viewed state through the existing CAS and durable write queue. No separate source-history provider, snapshot route or per-file recapture exists in the app.

Native synthetic fixtures do not establish production availability. Keep source, local fixture and real live results separate. A live gate needs the activated backend, signed native requests through the normal workspace boundary and real member workflows (see `inbox-network-acceptance.md`). A GitHub asset, signed APK or onboarding launch alone is not that acceptance. Release signing, version choice and AP Vault/Zapstore delivery remain separate manager-owned gates.
