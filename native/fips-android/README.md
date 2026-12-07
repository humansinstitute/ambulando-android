# Ambulando Android FIPS bridge

Derived from Nostr Browser `crates/wmapp-fips-android` at source revision
`33161c82e09754c1d2c52c837da711cf88f8a570` under the retained MIT license.
The JNI class/package and library name belong to Ambulando. This crate pins the
FIPS embedded API to the public `humansinstitute/fips` fork at
`730cd985a06c6671a9ab2a371264cbd338a95065`, based on upstream
`80f8f965aa872296edbce84ade9949ece2596602`;
Cargo.lock fixes its dependency resolution. The pin adds IPv4-only STUN
target selection for the IPv4 traversal sockets and fixed-text STUN failures.

Gradle builds arm64 with cargo-ndk from this source. Install the pinned Android
NDK (28.2.13676358), stable Rust with `aarch64-linux-android`, and cargo-ndk.
`ANDROID_NDK_HOME` can override the SDK's installed NDK path. The build uses
the Android SDK resolved by Gradle; generated libraries and target trees are
ignored and not committed. No keys or device identity are bundled.

The Android VPN service owns lifecycle, Android consent, protected UDP file
descriptors and app-only routes. The native bridge creates a separate private
transport identity in no-backup storage. Only public identity metadata crosses
JNI; application NIP-98 signing remains above transport. See
[direct FIPS transport](../../docs/direct-fips-transport.md).

Run `cargo test --locked` for packet/DNS/shutdown/private-identity checks.

The fork adds two generic embedded-host seams: `connect_nostr` coalesces
rendezvous requests for a selected public peer identity, and
`set_nostr_udp_initializer` initializes each STUN/offer/answer UDP socket
before any packet is sent. Android protects and binds these sockets to the
captured physical network and refuses them if that fails. Startup listener
sockets retain their existing descriptor handoff. No process-wide binding,
new mesh identity in the connection envelope, or endpoint-consent grant is
introduced by discovery.
