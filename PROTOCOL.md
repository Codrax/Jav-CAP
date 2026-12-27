# Jav CAP client API v1

HTTPS (self-signed certificate; pin the fingerprint the CAP prints at startup, or `curl -k` for testing)
on port **7720**. JSON in, JSON out. Devices use a different port and protocol (Jav-DCM/PROTOCOL.md).

## One port
Everything is on the HTTPS port (7720, the proxy's self-signed certificate):
- `/client/…` — the client API below (brains, apps). The same paths without `/client` still work for older clients.
- `/device` — WebSocket for device links (Jav-DCM/PROTOCOL.md, "Transports").
`cap.conf` sets it with `host` / `port` (older `client_host` / `client_port` still read). The old separate device
port (7721, raw TLS) was removed on 2026-12-26.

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
DELETE /clients/<uuid>                → {"ok":true}  removed from cap.conf (password login only: 403 for a device's own
                                                     login; 404 not there). Its link is closed.
POST /devices/register                {"uuid":…,"name":…,"key":…} → {"ok":true,"result":"added"|"updated"|"known"} (password login only)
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

## Brains (Jav instances)
Javs are **devices** of the proxy: an entry in `cap.conf` each (`[uuid] name= key=`, the brain prints its block on
first start and shows it in its debug UI), linked over the `/device` WebSocket like any device, with capability `ai`:

| action | args | result |
|---|---|---|
| `ai.tell` | `text, from?` | `{delivered}`: a message; that Jav tells its owner or acts on it |
| `ai.ask` | `text` | `{answer}`: that Jav thinks it through and answers (≤ 2 min) |
| `ai.info` | – | `{name, device, model, processor, state}` |

Called like any device action (`POST /client/clients/<uuid>/control`). Brains see each other in `/client/clients`.

```
GET  /client/brains                         → [DeviceStatus]   the Javs linked right now
POST /client/brains/claim  {id, score}      → {lead, winner, winnerName, claims}
```
**Wake referee** (`/brains/claim`, `id` = the brain's device uuid): every brain that heard the wake word claims it
with the wake word's score. Claims within 400 ms of the first are one round; the highest score leads (ties: the
earliest), the others stay out of that conversation. A brain with no other Jav linked leads at once.

## Notifications (the bucket)
Devices push what's new for the owner (Jav-Email: new mail, Jav-Matrix: new chat messages) as a link event
`{"t":"event","action":"notification","data":{source, title, text?, key?, at?}}` (Jav-DCM `DcmEngine.notify`). The proxy
keeps them in `cap-notifications.json` (private, beside cap.conf): the newest 500, none older than 7 days, one per
(device, key).
```
GET  /client/notifications?since=<id>&source=<cap>?  → {"items":[{id, device, deviceName, source, title, text, at, key}], "last": <newest id>}
POST /client/notifications/clear {upTo?: id, ids?: [id]} → {"ok":true,"cleared":n}   (no body = all)
```
The brains read them for "check my notifications" / a recap when the owner is back, and clear what was said.
