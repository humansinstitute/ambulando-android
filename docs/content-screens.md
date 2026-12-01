# Content screens: Tasks, Docs and Files (Android)

Adopts the mobile-relevant decisions of the UX lab's Phase 5 and Round 6 (`andymdavid/ambulando-swift`,
`LAB-CHANGELOG.md`, pinned at `db8c30a0a55ed602eab71be700c90777308f3c05`), final decisions only. It builds on
`visual-foundations.md`: the tokens, controls and 48dp touch targets are unchanged. Navigation, the Deck, the sidebar, the
document editor, backend routes and shared contracts are not changed.

## What a phone shows

| Lab (Mac table) | Android |
|---|---|
| Toolbar with Search, Sort, Group | Search field with New; a scrolling row of Sort and Group menu buttons (48dp) |
| Column labels, one-line rows | Two-line rows: ring and title, then size, channel, assignee, updated (wraps at large text) |
| Group rows with fold and + | Collapsible group headers with counts; a status group's + opens New task in that status |
| Tick boxes and bulk bar | Long press, Select, then a bottom bar: Status, Size, Assignee, Archive, Clear |
| ••• / right-click menu | Long-press menu: Open, Edit, Status, Size, Assignee, Add subtask, Select, Archive… |
| New task composer (6.4) | Full-screen composer with title, description, Status/Size/Assignee/Channel chips, Create more |
| Task screen rail (6.2) | Properties card (status, size menus; created by, created, updated) above subtasks and comments |
| Docs table (5.5b) | Search, Sort (Updated, Title), Group (None, Channel, Updated: Today / This week / Earlier) |
| Files table (6.1) and file screen (6.8) | Search, Sort (Updated, Name, Size, Kind), Group (Channel, Kind, None); kind word and readable size; inline preview |

Sort, group and folded groups are remembered per workspace and list in app preferences (`list-views`). They are view settings
on this device: nothing is sent to Tower and no other device sees them.

## Decisions

- **No manual order.** The lab keeps drag order per device only, because Tower has no task position. Android has no drag and
  never claims an order is shared. Default sort is Updated.
- **Archive and bulk changes use the existing writes.** Status, size, assignee and archive are each the same queued write, with
  the same version check, as changing one task. Archive asks first. Changes are sent one at a time, not all or nothing; a task
  whose change could not be queued stays selected and a line says so.
- **Docs have no bulk archive.** Android has no document-archive write; none was invented. Files have no bulk actions
  (Tower has none).
- **Preview.** Fetched on opening up to 25 MB with the checked download Save and Download already use, kept in the app cache;
  larger files wait for Show preview; locked, Unlock to preview. Images are decoded at a bounded size, PDFs draw their first
  eight pages (PdfRenderer), text shows the first 256 KB in mono with line numbers as plain text (HTML and scripts are never
  run). Anything else keeps Save, Download, Open and Share. Artefact files (documents, whiteboards, HTML, flows) still open
  in their own editors.
- **Labels.** The lab calls Rock/Pebble/Sand "Size"; the stored field is `priority`. Controls say Size; writes are unchanged.

## Not adopted

Task keys, due dates and labels (no such fields), the checkbox column, hover, keyboard row navigation, Quick Look, the
document screen (6.3) and the Deck (6.5), which are on hold or out of scope in the lab.

## Parity gaps to track

Web and iPhone follow separately. Android-only gap: document bulk archive needs a document-archive capability on the platform.
