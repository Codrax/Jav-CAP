# Jav-CAP

Part of **Jav** ("YOU-DEVICE"). Client access proxy: HTTPS API for clients + TLS links to every device
control module (DCM). Architecture: `../CLAUDE.md`. Client API: **PROTOCOL.md**. Device link and
actions: `../Jav-DCM/PROTOCOL.md`.

## Layout
```
service/src/main/kotlin/jav/cap/
  CapConfig.kt      cap.conf (INI): [cap] + one [uuid] section per device; PBKDF2 password hash
  Hub.kt            DeviceHub: adopts devices that dial /device, dials devices that have host=, one link per uuid, status flow, unknown devices
  Api.kt            ClientApi: Ktor/Netty HTTPS on 7720 (one port: /client/… API + /device WebSocket), tokens, /clients/<uuid>/control, audit log, /knowledge (hash-checked, cached), /brains
  BrainBus.kt       the wake referee (brains are devices with capability ai; counts the linked ones)
  CapDebugScreen.kt Compose debug UI (DebugTabs from Jav-DCM)
  Main.kt           headless / --debug-ui / --render-png; re-reads cap.conf every 2 s when it changes
```
Depends on `../Jav-DCM` through `includeBuild` (`jav.dcm:core` = link protocol + Ini, `jav.dcm:debug-ui`).

## Commands
```bash
./gradlew :service:run   |   ./gradlew :service:runDebug
java -cp "$(./gradlew -q :service:printClasspath | tail -1)" jav.cap.MainKt --config /tmp/cap/cap.conf --verbose
```

## Decisions
- The proxy is the source of truth for which devices it manages: uuid + key in cap.conf. A device
  without an entry is refused and listed under /unknown.
- cap.conf, `cap-tls.p12` and `cap-audit.log` are secrets or private: gitignored. Never commit them.
- Tokens are in memory only: a restart logs every client out.
- To harden later (from ../CLAUDE.md): per-client keys instead of one password, pin the CAP certificate
  in clients, E2E client↔device.
- Ports: one HTTPS port 7720: `/client/…` and the `/device` WebSocket (owner's call: "it's an HTTPS server after
  all"). cap.conf has just `host` / `port` (owner: no client_/device_ prefixes; old client_host/client_port are still
  read). The old raw-TLS device port 7721 is gone (2026-12-26). Devices listen on 7730 (proxy dials).
- The knowledge & personality sync server connects to the proxy as a peer with the `knowledge` capability;
  the proxy serves `GET /knowledge?hash=` from its copy (304 when unchanged). KnowledgeTest covers it.
- Javs are devices (owner's call): cap.conf entries with capability `ai` (ai.tell / ai.ask / ai.info), linked over
  /device. The brain also logs in as a client (password) for /client/…; the wake referee counts linked ai devices.
- The PC runs ufw: port 7720 must be allowed from the LAN for phones to reach the proxy.
- **Behind nginx** (owner: javy.025555.xyz with Let's Encrypt): `front_cert=` in cap.conf is the front's address
  (`https://name`: fetched like a browser, accepted only if CA-valid for the name, 127.0.0.1 tried with the same name if the
  name doesn't resolve here, cached 10 min: `FrontCert`) or its certificate file (fullchain.pem, never the key). A device-dialed login is then checked against the proxy's own
  certificate or that one (`Link.handshake(frontFingerprints)`); clients trust CA-issued certificates for the host name
  without pinning. nginx needs `proxy_http_version 1.1`, Upgrade/Connection headers, long `proxy_read_timeout`.
- **Releases** (owner): `./gradlew :service:createDistributable`, tar the app folder as `jav-cap-<v>-linux-x64.tar.gz`,
  `gh release create v<v>`. `JAV_VERSION` in service/build.gradle.kts. `--update` (jav.link.SelfUpdate) installs the
  latest release over the app folder; private repo → GH_TOKEN / GITHUB_TOKEN or `gh auth token`.
- **Pairing** (owner: "the password is needed only the first time"): a client logged in with the password POSTs
  `/devices/register {uuid, name, key}` (added to cap.conf, or name/key updated; applied at once; audited: `CapRegister`).
  Afterwards a registered device logs in as a client with its pairing key: `POST /auth/device {uuid}` → nonce, then
  `{uuid, nonce, mac = Auth.mac(key, "client", uuid, nonce, "")}` → token. Device sessions can't register devices (403).
- **Removing devices** (owner: Javy's Settings → Proxy → Manage clients): `DELETE /clients/<uuid>` with a password login
  (403 for a device login), `CapRegister.unregister` drops the `[uuid]` section (and its "# registered by a client" line),
  applied at once (the link closes), audited as `remove`.
- **Notification bucket** (owner: "notification buckets … part of the proxy"): `NotificationBucket` (Notifications.kt),
  fed by devices' `notification` link events (Hub.onNotification), `GET /notifications` + `POST /notifications/clear`;
  `cap-notifications.json` is private (gitignored). NotificationsTest.
