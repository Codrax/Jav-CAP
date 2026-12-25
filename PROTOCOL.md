# Jav CAP client API v1

HTTPS (self-signed certificate; pin the fingerprint the CAP prints at startup, or `curl -k` for testing)
on port **7720**. JSON in, JSON out. Devices use a different port and protocol (Jav-DCM/PROTOCOL.md).

## One port
Everything is on the HTTPS port (7720, the proxy's self-signed certificate):
- `/client/…` — the client API below (brains, apps). The same paths without `/client` still work for older clients.
- `/device` — WebSocket for device links (Jav-DCM/PROTOCOL.md, "Transports").
The old separate device port (7721, raw TLS) stays available while `device_port` is set in `cap.conf`; set it to
0 once every device dials 7720.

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

## Brains (Jav instances talking to each other)
Brains are clients: they log in with the password like any client, no `cap.conf` entry.
```
POST /brains/hello        {id, name, device}         → {ok, peers: [BrainPeer]}   every ~10 s; online while seen in the last 30 s
GET  /brains                                         → [BrainPeer]                the brains online
POST /brains/<id>/message {from, text, data?}        → {ok, id}                   into that brain's inbox; 404 if it isn't online
GET  /brains/<id>/inbox?wait=25000                   → [BrainMessage]             long poll: waits for messages, [] on timeout
POST /brains/claim        {id, score}                → {lead, winner, winnerName, claims}
```
`BrainPeer`: `id, name, device, since, lastSeen`. `BrainMessage`: `id, from, fromName, to, text, data?, sentAt`.

**Wake referee** (`/brains/claim`): every brain that heard the wake word claims it with the wake word's score.
Claims within 400 ms of the first are one round; the highest score leads (ties: the earliest claim), the others
get `lead: false` and stay out of that conversation. A brain alone online leads at once. The call blocks until
the round is decided (≤ 400 ms), long before the owner stops talking.
