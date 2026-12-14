# Android Transfers

Open Files and choose **Transfers** for the Wi-Fi preference. The active workspace also shows a transfer button above its navigation. The document pickers accept multiple items. The app reads through the temporary Android document grant and stages a private copy, so retrying a staged item needs no provider permission. Keep the app open until copying finishes. A process kill during this initial copy can require picking the source again.

## Scope and recovery

- Files use the existing write journal. Chat keeps the original draft target and attachment token. The journal binds the staged name, digest and request ID. A draft restored after restart must still refer to the attachment. The send keeps its existing frozen request and ID.
- The runtime selects either a PG channel or a Fresh Core record. It requires the multipart capability and provider limit before large uploads. A capability failure never routes to the other protocol. Small uploads and image sanitization keep their existing path. Multipart is unavailable for encrypted workspaces.
- The upload replays the original mutation and asks NStack which parts arrived. It checks each returned part against the staged source. At most three files and three parts can upload concurrently in the process. Files writes still run in their original queue order. Each 8 MiB part streams from disk. Only the checksum and length accompany a presigned PUT. URLs stay in memory.
- Pause and Wi-Fi changes apply at checkpoints. Already issued requests can finish. Cancellation requests a remote abort for a known session. If offline, server expiry must clean up that session. If a session has already expired, discard the failed transfer and select the source again.
- WorkManager can hold a data-sync foreground window while the originating runtime is unlocked. A cold worker cannot unlock a signer. Return to the original account and unlock to resume. Android background restrictions still apply.
- Downloads validate signed range responses and verify the complete SHA-256 before replacing a cached file. A failed download restarts from zero. Streaming playback uses a single bounded window, verifies each range and relies on the server's verified object. It does not hash an entire film before seeking.
- Stop a recording before sending. The MP4 container can change at close. **Send voice** keeps the existing chat and watch behavior. **Save as channel audio note** uses the PG audio note contract for eligible manual recordings and retains the local draft on failure. A retry reconciles an active-note conflict against the original object. The displayed transcription status comes from the returned record. Saving a recording does not start a transcription service.

## Upgrade and device checks

1. Compare the package, version code and signing certificate of the old and candidate builds. Install the candidate over the old build on an authorized test device without clearing storage. Verify identity, workspace selection, old drafts, voice review and queued small uploads.
2. Use an isolated writable channel. Select ten non-image files including a 700 MiB video. Verify confirmed bytes, speed, ETA, pause and resume. Disconnect, change workspace, restart and unlock. Check that only missing parts upload and only one message or File appears.
3. Exercise Wi-Fi-only mode, foreground notification restrictions, cancellation, permission removal, quota, expired tickets, session expiry and a corrupt staged copy. Inspect private staging and server cleanup. Confirm that neither logs nor notifications expose URLs or filenames.
4. Seek forward and backward on a physical device, verify downloaded hashes, then revoke access and try uncached ranges. Test voice recovery, playback, duplicate publication and server-reported transcription status. Repeat the small upload and encrypted workspace checks on an upgraded installation.
