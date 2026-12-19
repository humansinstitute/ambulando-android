# Internet access in installed workspace Napplets

The Android v3/v4 document adapter exposes `window.runtime.network.fetch(url)`.
Feature-detect the function before calling it. On older hosts show an unavailable
state and keep saved data usable. The Napplet chooses the public endpoint and
refresh schedule. No manifest migration or NStack proxy is involved.

```js
async function readPublicData(url) {
  if (!window.runtime?.network?.fetch) throw new Error("Update Ambulando for internet access")
  const response = await window.runtime.network.fetch(url)
  if (!response.ok) throw new Error("HTTP " + response.status)
  return response.json()
}
```

Pass one absolute HTTPS URL on port 443 of up to 4096 characters. Use a public DNS name
with public IPv4 service. The bridge accepts GET only (optional second argument `{method: "GET"}`), without credentials,
cookies, custom headers, fragments, redirects or IP literals. Responses
carry the HTTP status and up to 1 MiB of decoded body bytes. Use either
`.text()` or `.json()` once. Denial, expiry without renewed consent, transport
failure and policy violations reject the promise. Handle errors and avoid
immediate retry loops. At most four calls can be outstanding across pages.

The first request asks for explicit consent. The host remembers a denial,
one day, seven days or permanent access on this device for the verified
server, workspace, application namespace, viewer, publisher and Napplet ID.
Use **Internet access** in the Napplet menu to change it. A grant covers
any public destination, so only allow apps you trust with their readable data.
Changing the decision does not retract requests already sent. Pausing or
closing a page invalidates outstanding results. Ordinary HTML stays sandboxed.

Android 212 also sets a transport deadline for each timed grant. Expiry
cancels an active exchange. Shortening access cancels existing calls.
