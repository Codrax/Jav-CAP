# Jav CAP client API v1

HTTPS (self-signed certificate; pin the fingerprint the CAP prints at startup, or `curl -k` for testing)
on port **7720**. JSON in, JSON out. Devices use a different port and protocol (Jav-DCM/PROTOCOL.md).

## Auth
```
POST /auth/login   {"password":"…"}  → {"token":"…","expiresAt":<epoch ms>}      (token_hours, default 12)
POST /auth/logout                     → {"ok":true}
```
Every other call except `/health` needs `Authorization: Bearer <token>`.
- Wrong password: 401, after a 1 s delay.
- 5 failures in a row: logins locked for 60 s (429).
- The password is stored as a PBKDF2 hash (`password_hash=` in cap.conf). Write `password=…` to change it;
  on the next load the CAP replaces it with the hash.

## Devices ("clients" in the paths)
```
GET  /health                          → {"ok":true,"id":…,"version":…}
GET  /clients                         → [DeviceStatus]
GET  /clients/<uuid>                  → DeviceStatus
GET  /clients/<uuid>/capabilities     → {"ok":true,"data":{"platform":…,"active":[…],"all":[{id,title,description,actions,enabled,available,reason}]}}
POST /clients/<uuid>/control          {"action":"process.run","args":{"command":"uptime"},"timeoutMs":60000}
                                      → {"ok":true,"data":{…}}            200
                                      → {"ok":false,"error":"…"}           422 the device refused or the action failed
                                                                           503 not connected · 504 no answer · 404 not in cap.conf
GET  /unknown                         → devices that tried to connect but aren't in cap.conf (for pairing)
```
`DeviceStatus`: `uuid, name, host?, port?, connected, deviceName?, platform?, capabilities[] (active),
remote?, dialedByDevice?, since?, lastSeen?, lastError?`.

Actions and their arguments are listed in Jav-DCM/PROTOCOL.md under "Capabilities".
Every control call is logged to `cap-audit.log`: time, client IP, device, action, status, ms.

## Knowledge & personality
```
GET /knowledge?hash=<hash the client has, or empty>
    → 200 {"hash":"…","personality":"…","facts":["…"],"updatedAt":…}   new or changed
    → 304 (no body)                                                       the client's copy is current
    → 404 no knowledge server linked and nothing cached · 503 it didn't answer and nothing cached
```
The sync server links to the proxy like a device (an entry in cap.conf, same TLS + pairing key) and offers
the `knowledge` capability. The proxy keeps the last copy and asks the sync server at most every 3 s with
`knowledge.get {"hash":"<proxy's hash>"}`; it answers `{"unchanged":true}` or the whole object above.
So clients check by hash on every prompt and only the hash crosses the network while nothing changes.
