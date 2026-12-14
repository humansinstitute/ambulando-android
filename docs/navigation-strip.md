# Unified workspace and channel navigation

Ambulando uses one navigation model across Workspace and Channel locations:

- **Sidebar** chooses the location (Workspace Home, shortcuts, Solo, scopes, channels, DMs and workspace switcher).
- **Workspace avatar** in the top header (`context.home`) always jumps home to the current Workspace Deck (`AppSection.DECK` at `WorkContext.HOME`), clearing view lock and returning to root from any channel or tab.
- **Breadcrumb** (`context.bar`) shows the active location (`Home › <workspace>` or `<scope> › #<channel>`) and opens the sidebar.
- **Horizontal underlined tabs** (`SectionBar`, `section.bar`) sit directly below the location row in a two-line header: **Deck**, **Chat**, **Tasks**, **Docs**, **Files** (plus optional **Agents** and **Context** when enabled in Settings › Navigation).

Home no longer exists as a separate application view; saved route snapshots using `"home"` migrate cleanly to `AppSection.DECK` at `WorkContext.HOME`. Every workspace and every channel opens on its Deck by default.

Each tab maintains a minimum 48 dp touch target with single-line text and a crisp active underline indicator in both light and dark appearances. The tab strip scrolls horizontally on narrow screens or at large text sizes and resets its scroll offset on navigation identity changes while preserving it during live updates. On wide/tablet windows, the permanent sidebar owns location only and does not duplicate the view tabs. Existing focused-editor, full-screen canvas/thread, and chat keyboard chrome hiding rules continue to apply.

Chat and Agents are visible by default; Context starts hidden. Device-local visibility preferences in Settings › Navigation persist across restarts and compatible upgrades without changing the active section, stacks, drafts or explicit record links.
