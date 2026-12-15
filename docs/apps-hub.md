# Apps on Android

Apps is a workspace destination after Routines and before Solo. The former `toolbox` section key stays valid for saved navigation and direct routes. Apps is omitted from the section strip, so there is one top-level destination.

The adaptive grid combines the existing personal WApps, personal agent browser launchers, built-in Goals/Workspace Report/Daily Metrics, bookmarked File Napplets and installed workspace apps. Identities remain source-specific: WApp record ID, personal agent npub, File ID and workspace installation ID. Names are never deduplication keys. Logos use the existing storage/HTTPS image policy and initials fallback; Napplet manifest icons are retained.

WApps and personal agent links use the existing safe browser launch path. File and built-in Napplets use their existing native routes; workspace apps retain their existing native runtime and approval flow. Cached state is presentation, never new access authority. Existing unavailable/error states and host checks remain in force. Manage apps exposes the existing Add napplet, Install workspace app and uninstall controls without a separate Toolbox destination.

The Deck welcome card retains its greeting, context and Goals shortcut. Its Apps and personal-agent launcher stacks are removed; stored records, Solo navigation and agents are preserved.

All source reads remain in the active workspace runtime and partition. Personal app and agent queries pause when Apps is hidden, resume from local SQLite state and refresh through existing sync methods. Workspace app and File hosts keep their existing cached opening and authority behavior. No backend route, shared schema or record migration is introduced.

Platform parity: this document describes Android source behavior. Mac and web/iPhone validation and delivery are tracked independently on the originating feature task.

## Screening Room

Screening Room is moving to an installed v3 napplet that uses the generic [File and media bridge](napplet-media-bridge.md) (host runtime 4). The installed napplet is the single Apps entry for pilot users. The built-in route below stays available only behind the **Show the legacy built-in Screening Room (test)** switch in Manage apps while both are compared.

The built-in Screening Room napplet lists project Files in the active workspace. Its native interface owns all File reads and playback. No third-party script, bucket credential or public URL is required. The old HTML screening preview remains independent.

An agent with ordinary channel write access submits one private File named `<Project title>.screening.json` with MIME `application/json`. To change the lineup, create a revision of the same project File against its expected head. The project File’s immutable versions are separate from the films’ versions. The project contains references, never movie bytes.

```json
{
  "schema": "ambulando.screening.v1",
  "workspace_id": "00000000-0000-4000-8000-000000000001",
  "channel_id": "00000000-0000-4000-8000-000000000002",
  "title": "Interview edits",
  "description": "Review pacing",
  "videos": [
    {
      "file_id": "00000000-0000-4000-8000-000000000003",
      "version_id": "00000000-0000-4000-8000-000000000004",
      "title": "Opening",
      "note": "Check the pause before the first question."
    }
  ]
}
```

Use the actual workspace and channel IDs of the submission. Each video requires the File UUID of a video from that same channel and an exact immutable version UUID belonging to that File. Titles are required and allow 120 characters. Description and note are optional and allow 1,000 and 500 characters respectively. Each submission holds 1–32 films in up to 256 KiB of UTF-8 JSON.

The project list uses the local SQLite File and channel index, with normal background Files sync and manual refresh. A device whose initial channel listing is truncated at 200 recent Files may need to sync older submissions separately. Project opening and playback require a connection. The client checks access and current project identity again before downloading, verifies the chosen revision’s size and digest and plays it in memory. The submitted revision stays selected by default even after a newer upload. Leaving the player releases its media source. No private movie cache is shared with other apps.

The existing history reader rejects histories at 200 or more versions rather than presenting an incomplete picker. The original player requires an Android-supported video format and limits each download to the lesser of 100 MiB and one sixth of the app heap. The first version does not stream or transcode. The test suite includes a signed synthetic transport, SQLite index and Android player exercise with a synthetic H.264 asset.
