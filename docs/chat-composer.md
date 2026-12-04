# Chat composer input and message editing

Keyboard image commits, Android clipboard Paste and the explicit + menu Paste stage images through the existing
composer upload coordinator. They insert upload placeholders at the selection, then private storage Markdown when
uploading finishes. Remove cancels a pending upload and removes its placeholder; failed staged uploads retain Retry.
Completed uploads hand the exact verified bytes to the same boundary-scoped attachment cache used by authenticated
downloads before storage Markdown replaces the placeholder and staging is removed. Sending or reopening a message
therefore reuses the local copy without another download. Cache completion notifies the FILES readers used by inline
images and the image viewer; bitmap/query state is also keyed by the complete runtime boundary. Failed uploads keep
their staged bytes and Retry, and publish neither Markdown nor a completed cache copy.
No content URI is inserted as message text. Reading, privacy stripping and staging run on the IO dispatcher with the
existing 32 MiB bound. No media-library permission is needed.

The value-based Compose field retains TextFieldValue for caret, selection, IME composition, mention pills and
accessibility. `ComposerRichInput` wraps its platform input request: EditorInfo advertises `image/*`, native
InputConnection.commitContent and AndroidX/support compatibility commands use the same image handler. An IME
read-permission lease stays alive until staging completes, including cancellation before reading starts. The text
context menu supplies image Paste without coercing a URI to text. Ordinary text paste still follows the character
cap/large-text attachment policy; the explicit Paste action also handles plain text.

## Editing a sent message

Edit opens the main composer in channels and threads, with an Editing message banner, Save and Cancel. Mention
lookahead, @ insertion, image/file picking and paste remain available. Voice recording is disabled during an edit.
Stored mention tokens are decoded for editing and re-encoded into the body plus structured mentions when saved.
The original message id, channel, thread and row version go through the existing MESSAGE_EDIT durable write path.
The body update leaves existing attachment metadata intact. Text-file content editing remains a separate editor.

The reply draft's TextFieldValue and mentions are suspended while editing. Edit keystrokes never write over its stored
draft or staged text attachments. Save waits for durable enqueue; an enqueue failure leaves the edit available.
After enqueue or Cancel the reply text, selection and mentions return. Queued edits show the existing status,
Retry/Apply mine/Discard controls beside their message; a second edit is blocked until that write is resolved.

Edit-owned uploads are cancelled before restoring the reply, switching edited messages, or leaving the target.
A reply upload completing during an edit updates the suspended reply. Late callbacks cannot restore an old edit
into a newer session. Account/workspace ownership and current read-only/access checks also run at enqueue.
Unsaved message edits are screen-local and are cancelled on navigation; queued edits survive through the durable
write queue. There is no backend or schema change.

## Send ordering and artefact preparation

Draft saves, staged-attachment changes and enqueue are ordered per conversation target (connection, workspace,
channel, thread); edits and Chief of Staff tags are ordered per message. No remote request runs inside these local
lanes, so one conversation never waits for another's network work. Send first saves the text exactly as pressed and
captures that draft's durable revision (a monotonic per-store sequence, never reused) and staged attachments. Remote
artefact preparation (membership refresh, board/document save and exact version reads) then runs outside every lane
and can be cancelled from the composer; typing, paste and attaching stay available meanwhile and only Send waits. The
captured message is enqueued with exactly its captured attachments. The draft is cleared only if it still has the
captured revision; content is never compared, so text edited away and back, or cleared and retyped identically, is a
newer draft and stays, as do later attachments. The visible composer follows the same rule: it clears only when the
person has not edited it since Send, then shows the stored draft once the Send is queued.

The model holds at most one pending Send per exact target (full workspace boundary and conversation), so a recreated
composer or a repeated call finds the same Send instead of starting another; other conversations stay independent.
Cancel is offered only while the Send is preparing. Committing starts on the target's lane by atomically claiming the
commit phase, so a cancel either wins before that (nothing is ever queued) or is refused with "being queued" wording.
After the claim, the original identity (unlocked, same signer), workspace (still on the device, enabled, not removed)
and conversation (channel and thread not locally access-removed) are re-checked for that original boundary, never the
workspace now in front; a refused check or failed enqueue queues nothing, keeps the draft and leaves the lane working.
A board publish already in flight when a Send is cancelled completes and becomes that board's new base. Chief of Staff tagging reads the assignment and message first, then re-checks identity,
access and the edit queue on the message's lane before submitting.

## Regression checks

`ComposerIsolationTest` holds artefact preparation in one conversation and checks that another conversation's and
another workspace's draft and send reach SQLite meanwhile, that text and attachments added after Send stay in the
draft (including identical text retyped meanwhile), that a failed preparation keeps the draft and that a cancelled Send
queues nothing. It also holds preparation while the identity locks, the original workspace pauses or the conversation is
revoked (nothing queued, draft kept), refuses a second Send for the same target, holds the commit itself to check that a
late cancel is refused and the message is queued once, and checks that a failed commit leaves the lane alive.
`ArtefactSendResponsivenessTest` (dedicated emulator) repeats the held preparation, Cancel and identical-retype cases
through the real composer.

`UploadedImageRefreshTest` exercises a mounted bitmap reader while an authenticated download completes and asserts
that composer completion has cached local bytes before publishing Markdown. `UploadedImageFlowTest` drives the native
chat through failed upload, Retry, Send and reopen. `MultiWorkspaceRuntimeTests` checks the upload/cache handoff across
identical workspace ids on different Towers and refuses foreign workspace/app upload targets.

`ImagePasteInlineFlowTest` uses the actual composer and a separate-UID test keyboard, with synthetic Tower/storage.
Install a source app such as 2clip, share a synthetic image into it, install the debug app and test APK, and select
`studio.otherstuff.ambulando.android.test/studio.otherstuff.ambulando.app.integration.ComposerProbeIme` using `adb shell ime`.
After reinstalling the test APK, select another keyboard and then reselect the probe so Android rebinds the service.
Use a dedicated emulator only. The IME and its broadcast receiver exist solely in the test APK.

The tests cover MIME advertisement, native and compatibility commits, input-connection and floating-toolbar Paste,
explicit image/text Paste, channel/thread edit/tag/save/cancel, selection/draft restoration, queued offline edits and
upload cancellation across message switches. `ComposerUploadIsolationTest` forces late IO and cancellation before
read start to check permission release, draft isolation and staged-file cleanup. `ParityFlowTest` keeps the scrolling
regression for an edit whose original message leaves the viewport. `TextAttachmentFlowTest` exercises the existing
large-paste/file-content workflow.

These fixture tests prove Android delivery and canonical mutation construction, not live authenticated Tower acceptance
or a particular third-party keyboard's UI. Release upgrades must separately verify the stable certificate and retained
application data.

## Tag the nominated chief of staff

The message menu offers `Tag: <name>` for the viewer's own active editable messages when the current workspace/app has a nominated chief of staff. The label uses the existing profile directory, with the assignment display name as fallback. Inherited, read-only, deleted and inaccessible messages cannot be tagged.

The action refreshes the assignment and current message before appending the canonical agent token and matching structured mention through the existing signed revision edit queue. It preserves existing body content and mention entries; attachments and other metadata remain server-owned and are omitted from the PATCH. An already complete mention is a no-op. A queued edit blocks another tag attempt; failed saves retain the original message and the normal message edit retry/discard status. A concurrent server edit produces a conflict and refreshes the local message rather than overwriting it.

Android validation includes focused intent/eligibility and signed stale-edit reconciliation tests. Live edit routing and client interaction evidence must be recorded separately for each release; passing local tests does not establish an authenticated human UI interaction.
