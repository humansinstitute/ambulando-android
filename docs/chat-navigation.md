# In-app links and Back

Each section owns its root and record history. A link pushes onto the visible section. The linked route supplies
its own channel, leaving the sidebar filter and all other stacks intact. Search is a temporary record with a
saveable query and list position. Search text stays out of the persisted route JSON. External notifications
still enter the relevant section when there is no in-app source.

The shell saves covered screens by section, depth and record. A chat visit keeps its own visible message and
offset, even when another link opens the same conversation at a different message. Delayed navigation captures
a visit before suspension and checks it after resolution. A pop, tab change, newer link or workspace switch
invalidates the visit. An active thread or editor handles Back before the shell so it can checkpoint work.
Only a committed system Back performs the pop. Explicit attachment controls still manage thread artefacts.

## Starting a thread

Deck and the Chat inbox show an editable first message even when local channel rows are missing or a
channel refresh fails. Until a destination is available, text belongs to the open sheet and its scope.
There is no send action in this state. Cancel discards unassigned text. When a channel resolves or the
person chooses one, the editor appends that text to any existing channel draft and retains its mentions
and attachments. A scope change resets the unassigned text. Each bound draft stays with its own channel.

The composer shows a single scrolling row for tagged people, agents and images. The identity shown on
tap comes from the structured mention. A pending image opens from its own staged upload, then from its
storage object after upload. The editor retains the editable mentions and image placeholders or Markdown.

## Compact mobile conversation header

Below the 760dp tablet breakpoint, a conversation opened from Chat, Deck or Home owns the only top bar.
It keeps Back, the thread title and channel/participants, the accessible Thread artefacts button and Thread menu.
Pin/Unpin and Add to goal move into the labelled menu alongside the existing thread actions. Search, Notifications,
Browser, Settings and Open navigation remain available there. Android Back dismisses an open menu before leaving
the thread. The originating section stack, composer and artefact state remain mounted as before. No bottom
artefact switcher is added. Tablet chrome retains its existing layout.

When an attached HTML, whiteboard or document editor is ready, its own header replaces the artefact workspace
header on a narrow screen. Back, Artefacts and Discuss this remain directly accessible; versions and HTML comment
actions use labelled menus. Editor Save controls remain available. Loading, failed and pinned document views retain
a fallback header, including access to saved document versions and the current draft.

This is Android presentation behavior. iPhone and mobile-web single-bar parity are pending the approved overnight
catch-up; Android validation does not establish delivery on those clients.
