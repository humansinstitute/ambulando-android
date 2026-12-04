# Connecting to an NStack instance by QR

The Android connection screen accepts `nstack:instance:v1:` public metadata before
any workspace exists. Scan a QR with the phone camera, import an image, or paste
the copied code. These actions fill the input; **Check service** performs local
verification and shows the backend identity and available transport addresses.

The signed locator grants no membership or credentials. Its strict limit is 2200
UTF-8 bytes, including the prefix. Event/content field order, unpadded base64url,
canonical JSON, signature, service npub, FIPS peer/host and canonical HTTPS origin
are checked off the UI thread. At least one route must be present. FIPS is initially
preferred when available; the person can explicitly select HTTPS when advertised.
No error, cancellation or denial switches routes automatically. Default HTTP port
80 is omitted in canonical wire URLs. Internal FIPS boundary and provider grant
keys retain explicit `:80` to preserve installed connection/partition identities.

**Verify NStack and choose workspace** requests a fresh random nonce proof from
the selected origin's existing public installation identity-proof endpoint. It
sends no identity/app authentication. The signed proof must bind the exact original
URL, nonce, service and a short validity window. Existing saved service pins and
current identity/context are checked before entering Core setup. The descriptor
must match that same service and advertise Core workspace setup.

The existing Core flow then lists authorized workspaces or allows creation. A
workspace choice, app schema review, approval and opening remain separate actions.
Parsing, reviewing, cancelling or failing a proof never attaches a workspace.
Existing workspace-v3 locators retain their workspace-specific proof/access rules;
raw HTTPS and peer-bound FIPS addresses retain descriptor discovery.

The camera is a non-exported, single-shot offline ZXing Activity. Permission is
requested only after the scan action, camera resources pause with the Activity,
and a successful result closes capture. Rotation is supported; no captured image
is retained. Image import remains sampled to a 2048-pixel edge and requires one QR.
There is no onboarding deep-link receiver; external intents cannot approve setup.

## Verification boundaries

`InstanceConnectionTest` checks independent producer vectors, strict canonical
validation, signature/timestamp/nonce/service/URL failures, no-auth public requests,
and route isolation. `InstanceQrImageTest` decodes the producer's actual PNGs and
checks local review, explicit HTTPS selection, failed confirmation and raw entry.
The fixtures use documented historical verification clocks and synthetic keys.

`InstanceConnectionDeviceTest` exercises actual production AppModel and Compose
review/Core setup against a disposable NStack/Postgres runtime. Its opt-in
`instanceFixturePort` and `instanceSigningOrigin` arguments use an injected socket
bridge preserving exact original signed URLs/body bytes. This is not evidence of
physical phone optics, real mesh reachability, production HTTPS trust, or a shared
server deployment. Release and device results are recorded separately from source.
