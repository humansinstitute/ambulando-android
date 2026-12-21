# Android browser navigation and popups

The browser uses the device's Android System WebView, its normal user agent and a persistent `browser` profile.
Editors and artefacts retain separate profiles. Updating Android System WebView or Chrome is required when the
provider lacks the existing multi-profile, document-start script or message-listener features; isolation fails closed.

The browser WebView has explicit match-parent layout dimensions inside its Compose container. Without them,
WebView can treat the page as content-sized despite filling the screen visually: percentage-height and viewport-based
layouts can collapse an iframe to zero height while its resources and JavaScript still load. Native sizing gives
the page a definite viewport and follows container resizing without injecting CSS or changing page authentication.

HTTPS navigations stay with WebView, including server redirects and history. Browser-valid characters such as braces
and pipes in paths/queries are escaped for Java URI policy checks without decoding existing escapes or changing URL
structure. Invalid authorities, embedded credentials, backslashes, control characters, HTTP, local files and FIPS
addresses remain refused. This does not add a native networking proxy or a replacement user agent.

User-initiated `target=_blank`, `window.open` and POST form windows use `WebViewTransport`, preserving the actual
window, POST body and opener relationship. Each child has the same browser profile and its own document/signing
state. An opener-written `about:blank` document may emit no navigation or title callback; it must still be displayed
as a web page rather than the new-tab favourites screen. Such documents have no native Nostr signing origin.
Closing a selected child returns to its opener when that tab remains open. At the tab limit, popups are refused with
an explanation instead of evicting an existing tab. Automatic windows without a user gesture remain blocked.

Main-frame network, HTTP and certificate failures appear above the page. Subresource failures do not replace the
main page's status. HTTP error callbacks can precede page-start callbacks, so page-start must not erase their message.
Provisional URLs are tracked because certificate failures may precede page-start entirely. TLS failures are cancelled,
never bypassed. Reload, back, forward and new navigations clear the previous notice. Camera, microphone and location
requests remain denied, and existing file-flow and native Nostr permission checks remain in force.

## Repeatable validation

`BrowserNavigationTest` runs a real loopback TLS server with redirects, secure HttpOnly cookies, POST bodies, popup
opener communication, HTTP/subframe failures, invalid TLS and tab-limit fixtures. Its deliberately public disposable
key is in Android-test assets. Only the debug manifest trusts its test certificate, only for `localhost`; release
builds contain neither that trust configuration nor the private test key. The same certificate reached through
`127.0.0.1` must fail validation. This is a fixture trust anchor, never an SSL error-handler bypass.

`BrowserViewportTest` checks visible dimensions as well as loaded content for a cookie-protected same-origin frame
and nested frame. It covers container resizing, switching tabs, history and retained local storage; subframes still
receive no native Nostr provider. Its fixture contains no real dashboard or private user data.

Build `:app:assembleDebug :app:assembleDebugAndroidTest`, install both APKs on a dedicated emulator, then run
`androidx.test.runner.AndroidJUnitRunner` with the `BrowserNavigationTest`, `BrowserNostrTest`, `BrowserFilesTest`,
`EditorWebHostTest` and `SandboxedHtmlTest` classes. `BrowserLiveNavigationTest` is opt-in with instrumentation
argument `liveBrowserNavigation=true`; it reads public HTTPS pages and a cross-origin server redirect without signing
or account credentials. Public-site availability is separate from deterministic fixture correctness.

Device/vendor differences, third-party login providers, anti-embedded-browser restrictions, authenticated sites and
sites that require automatic popups still need field-specific reports. A passing public landing page does not verify
an authenticated workflow. No particular failing URL was supplied for the original report.

## Refresh and signer review

The bottom bar shows Refresh page beside the address for ordinary web tabs. Forward appears when
forward history exists. Refresh uses the selected WebView's reload path, preserving its session and
history. Blank start pages and installed sites omit the control. Stop loading remains in the menu.

The Nostr sheet groups the host and full origin, including any port. Scroll to review the action,
account and applicable permission scope. Allow once, remembered access and Deny retain their existing
decisions. Dismissing the sheet denies the request without remembering a decision.
