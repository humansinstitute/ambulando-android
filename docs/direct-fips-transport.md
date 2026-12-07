# Direct native FIPS connections

Android bundles the pinned FIPS 0.5 engine; Nostr Browser is optional. Enter a
canonical `http://<npub>.fips:<port>` NStack host or select FIPS from a verified
workspace QR or instance connection code. Scanning/importing an instance code opens
local review automatically. Confirm its route once: the foreground flow requests
Android VPN permission if needed, starts the transport, obtains exact endpoint
approval and resumes fresh service verification before workspace selection.
Workspace access and app schema approval remain separate. Cancel, changed input,
identity change and leaving the screen invalidate the continuation. A native UI
return is only a wakeup, never proof of permission or backend identity.

Android permits one VPN: starting Ambulando may replace another VPN. The bundled
VPN allows only Ambulando and routes only `fd00::/8`; it installs no default route,
IPv4 address, DNS server or DNS route. Ordinary DNS/HTTPS use Android's physical
network and Private DNS policy. Canonical FIPS peer lookup uses the private native
resolver directly. The active non-VPN network is preferred to arbitrary available
networks. Native UDP transport descriptors are protected and bound to that
physical network before establishing the VPN. No global process binding is used.
Transport startup is distinct from authenticated mesh connectivity and successful
NStack proof. Before opening an endpoint socket the bundled adapter waits at most
five seconds for an authenticated mesh peer. No peer produces a specific bootstrap
reachability error; a connected peer still does not establish NStack identity or
endpoint reachability. Manual start/check/stop and provider selection live under Advanced
connection settings; Settings also exposes stop and permission inspection/revoke.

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
Live endpoint leases are process-local, short-lived and bound to the captured VPN
network and generation. Allow once lasts up to ten minutes. Always allow stores
only the exact package, current certificate, unlocked signer identity, canonical
peer/port endpoint and NStack purpose. It permits a fresh lease after restart or
unlock; it stores no Network, grant, private key, signing permission, workspace
membership or schema consent. Settings lists these public bindings and can revoke
one endpoint while immediately closing its matching live leases. Certificate,
identity, peer or port changes require consent again. Android VPN permission is a
separate OS grant; this feature is not Android always-on VPN. Android VPN permission alone grants no
endpoint access. Bundled peers query the app-owned FIPS resolver directly for AAAA and validate its answer against the deterministic canonical-npub IPv6. This populates the engine’s full-peer identity cache while avoiding Android netd filtering on app-only ULA networks. Shared-provider DNS and every socket address must match that exact address. Redirects, proxies, public socket/DNS
fallback and noncanonical aliases are refused. Lock, disconnect, grant expiry,
VPN/underlay loss and VPN revocation close the affected I/O. Stop FIPS from Settings or its notification. After underlay loss the old lease
fails closed; an explicit foreground connection attempt starts on the current
network and obtains a fresh lease.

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
unit tests and a release build. For durable-signed release instrumentation, use
`scripts/release-build.sh -I scripts/fips-release-tests.init.gradle :app:assembleReleaseAndroidTest`.
The opt-in init script selects the Java runner, leaving Kotlin/Compose tests and
browser fixtures requiring debug-only CA resources on normal debug instrumentation. The target remains the optimized non-debug release APK. `FipsReleaseRunner` is a
small Java instrumentation entry point with no AndroidX/JUnit/Kotlin test-runtime
linkage; it runs real internet/route and private-provider permission checks under
the target UID with the same durable certificate. Run its `internet`, `remember`
and (after a process stop/restart) `revoke` modes with the explicit expected
certificate. Compose continuation tests use the normal debug instrumentation and
a synthetic read-only proof callback; report that scope separately. An additional init script can relocate
build outputs for isolation. `BundledFipsDeviceTest` is opt-in on an isolated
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

## Regression evidence and reachability boundary

`FipsInternetDeviceTest` exercises real DNS/HTTPS before, during and after VPN
startup on an owned device. `scripts/build-internet-probe.sh` builds a disposable
separate-package probe for the same comparison outside Ambulando; launch its
`InternetProbe` activity with a `stage` string and inspect `SeparateInternetProbe`
logcat. The fixture is never a release dependency. `FipsPermissionDeviceTest`
checks real certificate/provider consent, process restart, lock and explicit
revoke. `FipsConnectionUiDeviceTest` drives actual Compose/native consent with a
synthetic read-only verification callback; it establishes UI continuation, not
remote mesh success. `FipsBootstrapDeviceTest` diagnoses real authenticated peers
without a backend mutation or local socket bridge.

The reported DNS regression reproduced on the unchanged client and passed after
removing DNS capture. The separate probe stayed online in that reproduction;
a whole-phone outage was not reproduced. At this validation, the embedded static
bootstrap received no replies and real remote NStack connections still timed out.
A separate disposable host process using the same bootstrap also received no
handshake replies. These observations do not establish a working production mesh
or a fix on the reporting physical phone. Record current mesh acceptance separately
from the candidate's independently verified DNS, consent and UI behavior.

## Selected-peer rendezvous

After exact endpoint approval, a bundled request schedules authenticated Nostr
rendezvous for that endpoint's peer npub before waiting for a mesh route. The
wait is bounded to 30 seconds and remains cancellable; a running engine alone
is not readiness or NStack service proof. Repeated requests reuse the peer's
existing discovery/retry state. Static bootstrap reachability is not required
when direct rendezvous succeeds. Discovery adds no workspace, signer or schema
authority and does not change the signed connection-code format.

The pinned FIPS fork exposes a synchronous initializer for its private STUN
and NAT traversal sockets. The VPN service protects and binds each socket to
the selected physical Android network before its first packet; failure rejects
the socket. The startup UDP listener still uses the existing protected-fd
handoff. Ordinary DNS and IPv4 traffic retain Android's normal routing.

### Pre-workspace connection diagnostics

Connection review → Advanced connection settings → **Export FIPS diagnostics** is available before a workspace
is connected. After a failed Verify, export before stopping bundled FIPS. The share sheet carries a bounded,
process-local JSON report: installed version/certificate and Android API, selected transport, lifecycle and
physical-network categories, protected/bound socket counts, discovery admission and timeout stages, pinned
native relay/STUN/signalling/punch observations, authenticated-peer count, handshake state/resends and UDP
packet/error counters. No export automatically transmits anything.

The report projects a fixed vocabulary from the pinned runtime and numeric control fields; raw logs, keys,
tokens, payloads, network addresses, peer identities and workspace identifiers are excluded. Each stage history
is capped at 96 entries and control lists at 16 entries. Unknown errors/states are categorical and redacted.
Counters span engine restarts within the process; a new app process resets them. Missing stages mean unobserved,
not success; a relay notification is not proof of successful subscription or delivery, and a STUN observation
is not by itself proof of a usable public candidate. Export does not start or retry peer discovery. Shared Nostr
Browser failures remain separate: the report labels that selection but observes only Ambulando's bundled runtime.
Actual phone connectivity still requires a fresh guarded NStack verification on that phone.
