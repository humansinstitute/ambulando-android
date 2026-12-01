# Visual foundations (Android)

Adopts Phase 1 "Foundations" of the UX lab (`andymdavid/ambulando-swift`, `LAB-CHANGELOG.md`, pinned at commit
`db8c30a0a55ed602eab71be700c90777308f3c05`), final values only (including 1.4b, the Linear dark palette). Not adopted:
the lab's navigation, sidebar, Deck, chat or table redesigns (Phases 2-5), Mac-only hover and tooltip work.
Tokens live in `ui/theme/Amb.kt`; fonts in `res/font`. The Swift app follows these decisions (see "Deviations").

## Colour tokens

| Token | Light | Dark | Use |
|---|---|---|---|
| `background` / `card` | #FFFFFF | #0F1011 / #141516 | page / cards, sheets |
| `canvas`, `sidebar` | #F7F7F8 | #08090A | chrome, recessed grouping |
| `raised` | #FFFFFF | #1C1C1F | menus, popovers |
| `muted` | #F0F0F2 | #191A1B | secondary-button and chip fill |
| `selectedFill` | #E9E9ED | #232326 | selected row (ink text, no colour) |
| `hoverFill` | black 4% | white 5% | hover / pressed overlay (pointer devices only) |
| `foreground` (ink) | #1B1C1F | #F7F8F8 | content, headings |
| `secondaryForeground` | #45474D | #D0D6E0 | supporting content, previews |
| `mutedForeground` | #6B6E75 | #8A8F98 | metadata |
| `faint` | #72757C (lab #9A9CA3) | #7A7F88 (lab #62666D) | hints, placeholders, empty states |
| `border` / `borderStrong` | #EBEBEE / #DCDCE1 | #23252A / #34343A | hairlines / focused fields, popover edges |
| `primary` (single accent) | #6E56CF | #7C6AE6 | interaction only: controls, focus, cursor, mentions, unread |
| `primaryButton` | #6E56CF | #6E5BDC (lab #7C6AE6) | filled primary button, white label |
| `accent` / `accentForeground` | #F0EDFC / #5A43B8 | #24203A / #C6BBFF | soft accent fill and its text |
| `monogram` / `monogramForeground` | #E4E4E8 / #3A3B40 | #2A2B30 / #D0D1D6 | fallback avatars, property chips |
| `link` | #0B5CC7 | #8CC4FF | links, always underlined |
| `destructive`, `success`, `warning`, `info` (+ `*Background`) | unchanged | unchanged | semantic state, never flattened |

Ordinary unread (sidebar dot fallback, deck row edge, working/active agent state) uses `primary` or `primaryText`; a real workspace colour still tints its own dot. Passive property chips (task size, non-urgent priority, goal status) use the neutral `monogram` pair; interactive filters and pickers keep the accent fill. High-priority badges use the semantic `warning` on `warningBackground` (the old brand orange failed 4.5:1 on the dark badge fill). Headings are ink, never accent. Accent *text* uses `primaryText` (light `primary`; dark `accentForeground`). Unread has
one signal: an accent dot. Workspace colours stay as small identity cues (workspace avatar, switcher); content is neutral.

## Typography

Geist (Regular, Medium, SemiBold, Bold) and Geist Mono (Regular, Medium, Bold), SIL OFL 1.1 (`res/font`, licence in
`NOTICE.md`). The Material typography is Geist; headlines are semibold; the editorial serif is replaced by Geist
semibold. Monospaced code, IDs and keys use Geist Mono. Sizes stay in `sp`, so the system font scale applies. Tabular
figures are on for the Geist styles. Not changed: the document/editor WebView content fonts.

## Controls

`PrimaryButton` (filled accent), `SecondaryButton` (muted fill, ink label; destructive = red label), `GhostButton`
(no fill, `destructive = true` for a red label on delete/revoke/discard), `IconButton` (muted glyph). They keep Material's names so call sites
import them from `ui.theme`; callers must not shrink an icon button below 48dp with `Modifier.size`. Rounded 6dp, labels medium weight, **48dp minimum** touch height. Disabled
is 45% opacity. Pressed uses the overlay; hover only where a pointer exists.

## Spacing and surfaces

`Amb.Space`: 2 / 4 / 8 / 12 / 16 / 24 / 32dp. Radii 10 (panel) / 6 (control). Layers: sidebar < page < card < raised;
separation by shade first, then the softer hairline.

## Deviations from the lab (accessibility)

Measured WCAG contrast against the surface the token is used on:

- Lab `faint` is 2.74:1 (light) and 3.30:1 (dark): below 4.5:1 for text. Android's text-level `faint` is adjusted to 4.6:1 (light) / 4.7:1 (dark) on the page and card, one step below `mutedForeground`. Use it only on page or card surfaces.
- Every text token is checked at 4.5:1 or more on the surfaces it is used on (`AmbContrastTest`). `mutedForeground` is not 4.5:1 on filled or selected
  surfaces (4.2:1 on the light selected fill), so text on `muted`, `selectedFill` and `accent` fills uses `secondaryForeground`.
- Lab dark `primary` with a white label is 4.15:1. The filled button uses `primaryButton` (5.0:1). Accent text in dark
  uses `accentForeground` (8.9:1) rather than `primary` (4.4:1 on cards).
- Material `onError` is the dark ink (`#411710`) in dark appearance: white on the light-pink dark `destructive` is unreadable. Remaining Material
  widgets (switch, checkbox, cursor) use `primary` for non-text glyphs only (3:1); accent text always uses `primaryText`.
- Lab hit areas are 24-36pt on the Mac; mobile controls keep 48dp.

## Scope and limits

No navigation, Deck, chat-layout, table or record-screen redesign; no backend or contract change. Validation is by
unit tests, release build, lint and emulator captures (see the release handoff); physical-device checks are separate.
