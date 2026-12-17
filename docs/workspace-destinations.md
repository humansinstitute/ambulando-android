# Workspace destinations

The sidebar places Home, Goals and Routines together for each enabled workspace.
Home returns to the existing overview. Goals combines goals the signed-in member can read across
that workspace's channels and scopes. Goal details keep their original File identity and existing
revision-aware actions. Creating a goal still uses the member's checked personal Goals channel;
its setup and access controls do not govern the visibility of other workspace goals.

An older saved Reminders destination returns to Home. Existing private tasks stay in their original channel with the same IDs and permissions.
Routines retain their own schedule controls.
Destinations keep workspace boundaries, close the drawer, and use the existing per-workspace
navigation stacks and Back behavior. Goals and Routines routes survive process restoration.

File mention discovery uses complete paginated authorized channel reads instead of depending on
visiting Files or the background first page. The picker debounces input for 150 milliseconds and
reuses each channel's successful discovery for 30 seconds within its active runtime. Failed reads
show a warning with available cached candidates; denied channel File lists remove those Files
from discovery without claiming the channel itself was revoked. A workspace switch prevents
late responses from populating the wrong store. File selections retain native mention:file
references through insertion, sending and opening; a reference grants no additional access.

Core tests cover cross-channel goals, pagination, revocation and boundary
changes. Compose tests cover peer selection, route restoration/Back.
Device, signed release and publication evidence are tracked separately from source verification.

The task detail assignee control shows the selected avatar/name and opens searchable people and
agent choices from authorized workspace membership. It reuses the profile/avatar cache and initials
fallback. Search matches displayed names and keys; keyboard arrows/Enter choose a result, Escape
or Cancel discards the draft, and Save uses the existing revision-aware assignment queue. The
single-assignee editor preserves its existing atomic replacement/unassignment semantics; reading
a multiply assigned task does not rewrite its assignments.
