# Startup navigation

Ordinary Android cold startup opens the selected workspace on its Workspace Deck (`AppSection.DECK` at `WorkContext.HOME`, the Home location). The initial local workspace activation ignores the
previous session's saved scope/channel, and the first connected composition skips its historical section/record stacks.
This happens once per retained app model, not on every render, foreground event or launcher intent. The Workspace Deck decision
uses local state and adds no network work, authority or synchronization gate.

Explicit, verified notification destinations are applied after initial route restoration is settled and remain authoritative.
The existing Quick Capture shortcut is also retained. Android currently registers launcher, push-tap and Quick Capture
intent actions, not generic external URL routes. Existing in-app links and subsequent workspace navigation retain their
normal behavior. Activity recreation can restore the current session's stacks. Drafts and cached messages remain in the
same partition and are not erased by starting at Home.

A debug sample-only intent extra can request legacy launch restoration for the existing process-death regression suite.
Production ignores that extra. `HomeStartupDeviceTest` runs `leaveChat` and `coldHome` as separate instrumentation
invocations with a force-stop between them (`-e homeStartup leaveChat` / `-e homeStartup coldHome`). It checks a saved
chat and draft, Home on a fresh process, already-verified notification destination routing, Activity recreation and
ordinary in-process launcher navigation. It uses the synthetic Tower, not live FCM delivery.

Android sidebar dimensions remain 280dp on tablet windows (from 760dp), and at most 340dp for the compact overlay drawer.
These layouts have no manual width preference or width resizer. The narrower desktop sidebar request targets Mac;
shrinking the phone drawer to 60% would impair its controls. Window resizing continues to switch the existing compact
and tablet layouts without resetting conversation state.

Mac implementation/delivery is tracked separately. Web and iPhone parity remain pending nightly catch-up; Android
source and emulator checks do not establish their delivery or a signed Android release.
