# Direct native FIPS connections

Android bundles the pinned FIPS 0.5 engine; Nostr Browser is optional. Enter a
canonical `http://<npub>.fips:<port>` NStack host or select FIPS from a verified
workspace QR. Start bundled FIPS from the connection screen, approve Android's
VPN permission, then check/confirm the host and approve its exact endpoint.
The status button reports startup separately from host reachability. Android
permits only one VPN: starting Ambulando may replace another VPN. The VPN's
mesh and DNS routes apply only to Ambulando, with public DNS resolved through
the captured non-VPN network. It never binds the whole process to a VPN.

The connection screen also offers an explicit Nostr Browser shared-provider
choice for that origin. Existing saved FIPS connections retain that choice on
upgrade; new origins use the bundled runtime. A failure never chooses another
provider or falls back to HTTPS. Ordinary HTTPS connections retain their current
transport. Android 11 or newer is required for the scoped VPN/grant adapter.

## Ownership and security

`native/fips-android` derives from Nostr Browser's MIT-licensed Android bridge,
with its license retained. Its Cargo dependency pins FIPS to
`80f8f965aa872296edbce84ade9949ece2596602`; Cargo.lock pins dependencies. Gradle
builds arm64 JNI from source using cargo-ndk and an installed Rust Android target.
The app does not depend on Browser binaries or a separate installed engine.
The app-owned transport identity is created privately in no-backup storage,
separate from the person's Nostr signing identity. No private key crosses JNI.

A non-exported same-UID provider reuses the audited endpoint-grant policy and
the existing scoped HTTP/SSE adapter. External apps cannot obtain its grants.
Endpoint permission is explicit, process-local, short-lived and bound to the
captured VPN network and generation. Android VPN permission alone grants no
endpoint access. Bundled peers query the app-owned FIPS resolver directly for AAAA and validate its answer against the deterministic canonical-npub IPv6. This populates the engine’s full-peer identity cache while avoiding Android netd filtering on app-only ULA networks. Shared-provider DNS and every socket address must match that exact address. Redirects, proxies, public socket/DNS
fallback and noncanonical aliases are refused. Lock, disconnect, grant expiry,
VPN/underlay loss and VPN revocation close the affected I/O. Stop FIPS from
Settings or its notification; restart explicitly after network loss.

The public descriptor must advertise the selected endpoint, peer and port in
its existing `tower.transports.fips` binding. Its service identity remains
independent of its transport peer. QR connection retains the fresh signed
nonce proof and exact workspace/application checks. NIP-98 signs the original
HTTP FIPS URL and exact body above transport. No NStack API/schema change is
required. Signed same-peer file routes and the existing 8 MB upload limit are
retained; external presigned transfers cannot bypass the peer grant.

Sync scheduling, SQLite observation, offline content and durable write queues
are unchanged. Runtime startup is an explicit foreground action and never a
prerequisite for drawing cached content. Background workers cannot acquire VPN
or endpoint consent. Native embedded-browser/WebSocket FIPS is still separate
and unsupported by this HTTP/SSE adapter.

## Validation and delivery

Run the core FIPS/descriptor tests, Android FIPS Robolectric suite, Rust bridge
unit tests and a release build. `BundledFipsDeviceTest` is opt-in on an isolated
test emulator: supply an authorized public `fipsOrigin`. The run approves Android’s VPN dialog on the isolated fixture. It requires Browser to be absent, starts the real
bundled engine, opens the endpoint consent prompt, fetches/parses the actual
NStack descriptor and checks fresh consent after release and denial after stop.
This test does not prove physical-device battery behavior or a real-account
upgrade. Record actual outcomes and failures on the feature task.

Mac support uses the installed FIPS daemon through its scoped native interface;
it does not bundle, install, repair or restart the system daemon. Mac source
and build validation are distinct from installation on another Mac. iPhone
requires its own supported native FIPS runtime/entitlement integration; ordinary
web browsers cannot be assumed to offer direct FIPS sockets. Track those parity
gaps separately. Release publication and physical-device acceptance require
the normal AP Vault/Zapstore and device evidence.
