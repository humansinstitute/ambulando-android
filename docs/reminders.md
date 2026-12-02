# Personal reminders

The pinned **Reminders** shortcut opens a lightweight **Note to Self** list of the signed-in human's existing private channel tasks. It uses canonical task records and the existing task detail and completion actions. There is no second reminder store, task migration or scheduling change.

The default list includes all nonterminal tasks in that channel, including unassigned tasks and Backlog, Review and Blocked. **Show completed** includes Done; archived/deleted tasks remain hidden. Pending status writes update the list immediately; rejected changes restore the saved state and retain existing retry/discard controls. Unassigning a task does not remove it from its personal channel's list. The channel-scoped local query has no 500-task prefilter cap.

The destination renders before network work. It does not change the shared navigation context, rediscover the workspace or refresh every channel's tasks. Local metadata resolves exactly one accessible DM with singleton `participant_npubs` matching the verified signed-in human; a matching display name supplies no authority. Missing membership, missing/ambiguous destinations, loading, empty and update failures have explicit states. Existing runtime discovery/realtime recovery continues independently.

Only that channel's tasks refresh through the workspace's keyed scheduler. Successful reads are reused for 60 seconds across visits with an explicit workspace/account/channel freshness key; a queued overlapping visit rechecks freshness before fetching. **Refresh** bypasses freshness for that channel. Permissions and identity are rechecked after a suspended read. The serialized task writer also checks the captured local access/membership revision before applying the list, so revocation between the check and the database write cannot restore a task. No screen-owned polling loop or detached job is added; observers dispose with the screen. Account lock/workspace switching retain the existing runtime partition boundaries. Back from task detail returns to this list.

The task detail assignee control shows the selected avatar/name and opens searchable people and
agent choices from authorized workspace membership. It reuses the profile/avatar cache and initials
fallback. Search matches displayed names and keys; keyboard arrows/Enter choose a result, Escape
or Cancel discards the draft, and Save uses the existing revision-aware assignment queue. The
single-assignee editor preserves its existing atomic replacement/unassignment semantics; reading
a multiply assigned task does not rewrite its assignments.

The chat header and selected-message menus still offer **Remind me**. This saves an ordinary Ready
task assigned to the signed-in human in their existing private Note to Self DM. It does not schedule
a notification. Saving verifies the real human with `/me`, discovers complete authorized scope/channel
pages, and rejects missing, ambiguous, archived or unavailable destinations. It never provisions a
channel or matches a display name. The selected source is read again through its authenticated route.
Tasks retain raw Markdown, links and a native reference back to the source message.

Before a create request is sent, its random request ID, destination and body are persisted under the
connection/workspace/human/source boundary. A mutex serializes saves. Retries reuse those exact bytes
and the existing task-create replay contract. Failed or uncertain requests never show success. The
returned task must match the workspace, destination and human before **Open task** becomes available.
Retries never reset an existing task's state. Independent devices can save separate copies.

Opening the source performs a fresh authorized message read and navigates to its conversation with
the message highlighted. Native references grant no additional access. Other clients require their
own parity validation; source tests, device checks and release delivery are separate evidence.
