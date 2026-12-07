# Apps on Android

Apps is a workspace destination after Routines and before Solo. The former `toolbox` section key stays valid for saved navigation and direct routes. Apps is omitted from the section strip, so there is one top-level destination.

The adaptive grid combines the existing personal WApps, personal agent browser launchers, built-in Goals/Workspace Report/Daily Metrics, bookmarked File Napplets and installed workspace apps. Identities remain source-specific: WApp record ID, personal agent npub, File ID and workspace installation ID. Names are never deduplication keys. Logos use the existing storage/HTTPS image policy and initials fallback; Napplet manifest icons are retained.

WApps and personal agent links use the existing safe browser launch path. File and built-in Napplets use their existing native routes; workspace apps retain their existing native runtime and approval flow. Cached state is presentation, never new access authority. Existing unavailable/error states and host checks remain in force. Manage apps exposes the existing Add napplet, Install workspace app and uninstall controls without a separate Toolbox destination.

The Deck welcome card retains its greeting, context and Goals shortcut. Its Apps and personal-agent launcher stacks are removed; stored records, Solo navigation and agents are preserved.

All source reads remain in the active workspace runtime and partition. Personal app and agent queries pause when Apps is hidden, resume from local SQLite state and refresh through existing sync methods. Workspace app and File hosts keep their existing cached opening and authority behavior. No backend route, shared schema or record migration is introduced.

Platform parity: this document describes Android source behavior. Mac and web/iPhone validation and delivery are tracked independently on the originating feature task.
