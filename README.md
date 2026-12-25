# Jav-CAP: client access proxy

Part of **Jav**, a local-first voice assistant. The CAP is the one door between Jav's clients (the AI
brain, apps) and the owner's devices:
- an **HTTPS API** for clients (password → expiring token): [PROTOCOL.md](PROTOCOL.md);
- an **encrypted link** to every registered device control module (DCM, repo `Jav-DCM`), whoever dials.

Later: links to other AI instances, knowledge sync.

![debug UI](docs/debug-ui.png)

## Run
Needs `../Jav-DCM` checked out next to this repo (shared link library).
```bash
./gradlew :service:run                 # headless; first start writes cap.conf and prints a new client password
./gradlew :service:runDebug            # with the debug window
./gradlew :service:createDistributable # standalone app with its own JRE
```
Add a device: paste the block its DCM shows into `cap.conf`. Add `host=` if the proxy should connect to
it. The file is re-read on save.

```bash
T=$(curl -sk -X POST https://localhost:7720/auth/login -d '{"password":"…"}' | jq -r .token)
curl -sk -H "Authorization: Bearer $T" https://localhost:7720/clients
curl -sk -H "Authorization: Bearer $T" -X POST https://localhost:7720/clients/<uuid>/control -d '{"action":"notify.show","args":{"text":"hi"}}'
```
