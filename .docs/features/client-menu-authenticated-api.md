# Steam-authenticated requests from client Lua

`ApocBRClientApi.requestAuthenticated(method, path, body)` queues a `GET` or
`POST` on the configured client API origin. It returns a request ID, or Lua
`nil` when the request cannot be queued. Pass `nil` for a GET body and a JSON
string for POST.

```lua
local requestId = ApocBRClientApi.requestAuthenticated(
    "GET", "/api/v1/client-menu/auth/proxy/status", nil)
-- On a later UI update, when requestId is non-nil:
local result = ApocBRClientApi.poll(requestId)
```

`poll` returns `nil` until completion and then consumes the result. The result
contains `ok`, `status`, and `body`. On an HTTP response, `body` contains the raw
response text. A bridge or ticket failure returns a diagnostic string instead.

New player-facing endpoints use `/api/v1/client-menu/player/...`. The bridge
also accepts the existing username and proxy status and activation routes.
For those older routes it supplies the current user's Steam ID automatically.

Java acquires Steam tickets on the Steam callback thread, shares an in-flight
exchange across concurrent API calls, and caches the resulting bearer in
memory for the current Steam user. The existing game login exchange uses its
own credential because it is redeemed at login. A server authentication
challenge (`401` with `WWW-Authenticate: Bearer`) allows one exchange and
retry. Transport failures and other HTTP responses go back to Lua as results.
