package jav.cap

import jav.dcm.LogLevel
import jav.link.LinkException
import jav.link.LinkJson
import jav.link.TlsIdentity
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.send
import jav.link.QueueFrameChannel
import kotlin.time.Duration.Companion.seconds
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.queryString
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.route
import io.ktor.utils.io.toByteArray
import io.ktor.websocket.readText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * HTTPS API for clients (the brain, apps): password → expiring token, device list, control. See PROTOCOL.md.
 */
class ClientApi(
    private val identity: TlsIdentity,
    private val hub: DeviceHub,
    private val config: () -> CapConfig,
    private val log: (LogLevel, String) -> Unit,
    private val auditFile: File?,
    /** POST /devices/register {uuid, name, key}: adds the device to cap.conf (Main applies it at once). */
    private val register: (uuid: String, name: String, key: String) -> String = { _, _, _ -> throw IllegalStateException("registration is off") },
    /** DELETE /clients/<uuid>: removes the device from cap.conf (Main applies it at once). False = not there. */
    private val unregister: (uuid: String) -> Boolean = { throw IllegalStateException("removing devices is off") },
    /** What devices pushed (GET /notifications, POST /notifications/clear). */
    private val notes: NotificationBucket = NotificationBucket(null),
) {
    /** [device]: logged in as a registered device (its pairing key), null = with the password. */
    private data class Session(val expiresAt: Long, val from: String, val device: String? = null)
    /** Device-login challenges: nonce → (uuid, expires). Single use. */
    private val challenges = ConcurrentHashMap<String, Pair<String, Long>>()
    private val tokens = ConcurrentHashMap<String, Session>()
    /** The wake referee. Brains are devices with the "ai" capability. */
    val brains = BrainBus(
        othersOnline = { id -> hub.devices.value.values.count { it.connected && "ai" in it.capabilities && it.uuid != id.lowercase() } },
        nameOf = { id -> hub.devices.value[id.lowercase()]?.name ?: id },
    )
    private val random = SecureRandom()
    @Volatile private var failures = 0
    @Volatile private var lockedUntil = 0L
    private var server: io.ktor.server.engine.EmbeddedServer<*, *>? = null

    val activeSessions get() = tokens.values.count { it.expiresAt > System.currentTimeMillis() }

    /**
     * One HTTPS port with the proxy's own certificate: the client API (/client/…, and the old paths) and the device
     * link as a WebSocket at /device (same handshake and pairing keys as the old TLS device port).
     */
    fun start(host: String, port: Int) {
        val pw = identity.serverKeyPassword
        server = embeddedServer(Netty, configure = {
            sslConnector(identity.serverKeyStore, identity.serverKeyAlias, { pw }, { pw }) { this.host = host; this.port = port }
        }) { module() }.start(wait = false)
        log(LogLevel.INFO, "Client API on https://$host:$port/client/… · devices: wss://$host:$port/device")
    }

    private fun Application.module() {
        install(WebSockets) { pingPeriod = 20.seconds; timeout = 70.seconds }
        routing {
            webSocket("/device") { deviceSocket(this) }
            route("{...}") { handle { serveHttp(call) } }
        }
    }

    /** A device on the HTTPS port: its WebSocket becomes a link channel; the handler lives as long as the link. */
    private suspend fun deviceSocket(ws: DefaultWebSocketServerSession) {
        val remote = "${ws.call.request.origin.remoteHost}:${ws.call.request.origin.remotePort}"
        lateinit var ch: QueueFrameChannel
        ch = QueueFrameChannel(remote, { ws.send(Frame.Text(it)) }, { ws.launch { runCatching { ws.close() } } })
        val reader = ws.launch {
            try { for (f in ws.incoming) if (f is Frame.Text) ch.deliver(f.readText()) } finally { ch.end() }
        }
        hub.acceptChannel(ch)
        ch.awaitClosed()
        reader.cancel()
    }

    private suspend fun serveHttp(call: ApplicationCall) {
        val m = call.request.httpMethod.value
        val req = Req(m, call.request.path(), call.request.queryString(), call.request.origin.remoteHost, { call.request.headers[it] },
            if (m == "POST" || m == "PUT") call.receiveChannel().toByteArray() else ByteArray(0))
        // The handlers block (device requests, long polls, the wake referee): off the event loop.
        withContext(Dispatchers.IO) { runCatching { handle(req) }.onFailure { e -> send(req, 500, err(e.message ?: "error")) } }
        if (req.status == 304) call.respond(HttpStatusCode.NotModified)
        else call.respondBytes(req.response ?: ByteArray(0), ContentType.Application.Json, HttpStatusCode.fromValue(req.status))
    }

    fun stop() { server?.stop(500, 1_000) }

    private fun handle(ex: Req) {
        // /client/… is the API; the old paths without the prefix still work (clients not updated yet).
        val path = ex.path.trimEnd('/').let { if (it == "/client" || it.startsWith("/client/")) it.removePrefix("/client") else it }.ifEmpty { "/" }
        val method = ex.method
        val remote = ex.remote
        when {
            path == "/health" -> return send(ex, 200, obj("ok" to true, "id" to config().id, "version" to (System.getProperty("jav.version") ?: "dev")))
            path == "/auth/login" && method == "POST" -> return login(ex, remote)
            path == "/auth/device" && method == "POST" -> return deviceLogin(ex, remote)
        }
        val token = ex.header("Authorization")?.removePrefix("Bearer ")?.trim()
        val session = token?.let { tokens[it] }
        if (session == null || session.expiresAt < System.currentTimeMillis()) {
            if (token != null) tokens.remove(token)
            return send(ex, 401, err("log in first: POST /auth/login {\"password\":…}, then Authorization: Bearer <token>"))
        }
        val parts = path.split('/').filter { it.isNotEmpty() }
        when {
            path == "/auth/logout" && method == "POST" -> { tokens.remove(token); send(ex, 200, obj("ok" to true)) }
            path == "/devices/register" && method == "POST" -> {
                // Pairing needs the password (owner); a device's own login can't add other devices.
                if (session.device != null) return send(ex, 403, err("registering devices needs the password"))
                val b = runCatching { LinkJson.parseToJsonElement(ex.body.decodeToString()).jsonObject }.getOrNull()
                    ?: return send(ex, 400, err("JSON body: {\"uuid\":…,\"name\":…,\"key\":…}"))
                val uuid = b["uuid"]?.jsonPrimitive?.content.orEmpty(); val key = b["key"]?.jsonPrimitive?.content.orEmpty()
                val name = b["name"]?.jsonPrimitive?.content.orEmpty()
                val result = try { register(uuid, name, key) } catch (e: Exception) { return send(ex, 400, err(e.message ?: "can't register")) }
                log(if (result == "known") LogLevel.DEBUG else LogLevel.INFO, "device $name ($uuid) registered by $remote: $result")
                if (result != "known") auditFile?.let { f -> runCatching { f.appendText("${java.time.Instant.now()}\t$remote\tregister\t$uuid\t$name\t$result\n") } }
                send(ex, 200, obj("ok" to true, "result" to result))
            }
            path == "/clients" && method == "GET" ->
                send(ex, 200, LinkJson.encodeToJsonElement(ListSerializer(DeviceStatus.serializer()), hub.devices.value.values.sortedBy { it.name }))
            path == "/unknown" && method == "GET" ->
                send(ex, 200, LinkJson.encodeToJsonElement(ListSerializer(UnknownDevice.serializer()), hub.unknown.value))
            parts.firstOrNull() == "brains" -> brainsApi(ex, parts, method)
            path == "/notifications" && method == "GET" -> {
                val q = ex.rawQuery.orEmpty().split('&').filter { '=' in it }.associate { it.substringBefore('=') to java.net.URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) }
                val list = notes.list(q["since"]?.toLongOrNull() ?: 0, q["source"]?.ifBlank { null })
                send(ex, 200, buildJsonObject {
                    put("items", LinkJson.encodeToJsonElement(ListSerializer(Notification.serializer()), list))
                    put("last", JsonPrimitive(notes.last))
                })
            }
            path == "/notifications/clear" && method == "POST" -> {
                val b = runCatching { LinkJson.parseToJsonElement(ex.body.decodeToString()).jsonObject }.getOrNull() ?: JsonObject(emptyMap())
                val ids = (b["ids"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { it.jsonPrimitive.longOrNull }?.toSet()
                val n = notes.clear(b["upTo"]?.jsonPrimitive?.longOrNull, ids)
                send(ex, 200, obj("ok" to true, "cleared" to n))
            }
            path == "/knowledge" && method == "GET" -> knowledge(ex, ex.rawQuery.orEmpty()
                .split('&').firstOrNull { it.startsWith("hash=") }?.substringAfter('=')?.let { java.net.URLDecoder.decode(it, Charsets.UTF_8) }.orEmpty())
            parts.size == 2 && parts[0] == "clients" && method == "DELETE" -> {
                // Like registering: the password only (owner), never a device's own login.
                if (session.device != null) return send(ex, 403, err("removing devices needs the password"))
                val uuid = parts[1].lowercase()
                val name = hub.devices.value[uuid]?.name ?: uuid
                val removed = try { unregister(uuid) } catch (e: Exception) { return send(ex, 400, err(e.message ?: "can't remove")) }
                if (!removed) return send(ex, 404, err("no device $uuid in cap.conf"))
                log(LogLevel.INFO, "device $name ($uuid) removed by $remote")
                auditFile?.let { f -> runCatching { f.appendText("${java.time.Instant.now()}\t$remote\tremove\t$uuid\t$name\tremoved\n") } }
                send(ex, 200, obj("ok" to true))
            }
            parts.size == 2 && parts[0] == "clients" && method == "GET" -> {
                val d = hub.devices.value[parts[1].lowercase()] ?: return send(ex, 404, err("no device ${parts[1]} in cap.conf"))
                send(ex, 200, LinkJson.encodeToJsonElement(DeviceStatus.serializer(), d))
            }
            parts.size == 3 && parts[0] == "clients" && parts[2] == "capabilities" && method == "GET" ->
                control(ex, parts[1].lowercase(), "capabilities", JsonObject(emptyMap()), 15_000, remote)
            parts.size == 3 && parts[0] == "clients" && parts[2] == "control" && method == "POST" -> {
                val body = runCatching { LinkJson.parseToJsonElement(ex.body.decodeToString()).jsonObject }.getOrNull()
                    ?: return send(ex, 400, err("JSON body: {\"action\":\"…\",\"args\":{…}}"))
                val action = body["action"]?.jsonPrimitive?.content ?: return send(ex, 400, err("missing action"))
                val args = (body["args"] as? JsonObject) ?: JsonObject(emptyMap())
                val timeout = body["timeoutMs"]?.jsonPrimitive?.longOrNull ?: 60_000L
                control(ex, parts[1].lowercase(), action, args, timeout.coerceIn(1_000, 600_000), remote)
            }
            else -> send(ex, 404, err("unknown endpoint $method $path"))
        }
    }

    private fun control(ex: Req, uuid: String, action: String, args: JsonObject, timeoutMs: Long, remote: String) {
        if (uuid !in hub.devices.value) return send(ex, 404, err("no device $uuid in cap.conf"))
        val t0 = System.currentTimeMillis()
        val (code, body) = try {
            val res = runBlocking { hub.request(uuid, action, args, timeoutMs) }
            if (res.ok == true) 200 to obj("ok" to true, "data" to (res.data ?: JsonObject(emptyMap())))
            else 422 to obj("ok" to false, "error" to (res.error ?: "failed"))
        } catch (e: LinkException) {
            (if (e.message == "device not connected") 503 else 504) to err(e.message ?: "link error")
        }
        val ms = System.currentTimeMillis() - t0
        val name = hub.devices.value[uuid]?.name ?: uuid
        if (action != "capabilities") log(if (code == 200) LogLevel.INFO else LogLevel.WARN, "$remote → $name: $action → $code · $ms ms")
        auditFile?.let { f -> runCatching { f.appendText("${java.time.Instant.now()}\t$remote\t$uuid\t$action\t$code\t$ms\n") } }
        send(ex, code, body)
    }

    // ---- knowledge & personality: served from the sync server, which links to the proxy like a device ----

    @Volatile private var knowledgeCache: JsonObject? = null
    @Volatile private var knowledgeCheckedAt = 0L

    /**
     * GET /knowledge?hash=<what the client has>. The proxy keeps the last copy and asks the sync server
     * (a linked peer with the `knowledge` capability) with its own hash, at most every 3 s; the sync server
     * answers {"unchanged":true} or the whole knowledge. Same hash as the client → 304, no body.
     */
    private fun knowledge(ex: Req, clientHash: String) {
        val now = System.currentTimeMillis()
        val provider = hub.devices.value.values.firstOrNull { it.connected && "knowledge" in it.capabilities }
        var cached = knowledgeCache
        if (provider == null && cached == null) return send(ex, 404, err("no knowledge server linked to the proxy"))
        if (provider != null && now - knowledgeCheckedAt > 3_000) {
            knowledgeCheckedAt = now
            val have = cached?.get("hash")?.jsonPrimitive?.content.orEmpty()
            try {
                val res = runBlocking { hub.request(provider.uuid, "knowledge.get", buildJsonObject { put("hash", JsonPrimitive(have)) }, 5_000) }
                val data = res.data as? JsonObject
                if (res.ok == true && data != null && data["unchanged"]?.jsonPrimitive?.content != "true" && data["hash"] != null) {
                    knowledgeCache = data; cached = data
                    log(LogLevel.INFO, "Knowledge updated from ${provider.name}: ${data["hash"]!!.jsonPrimitive.content.take(12)}")
                }
            } catch (e: Exception) {
                log(LogLevel.WARN, "Knowledge server ${provider.name}: ${e.message}")
            }
        }
        val k = cached ?: return send(ex, 503, err("knowledge server didn't answer"))
        if (clientHash.isNotEmpty() && clientHash == k["hash"]?.jsonPrimitive?.content) {
            ex.status = 304
            return
        }
        send(ex, 200, k)
    }

    // ---- brains: presence, messages between them, who answers a shared wake word -------------------------

    private fun brainsApi(ex: Req, parts: List<String>, method: String) {
        fun body() = runCatching { LinkJson.parseToJsonElement(ex.body.decodeToString()).jsonObject }.getOrNull() ?: JsonObject(emptyMap())
        when {
            // The Javs linked right now (devices with the "ai" capability).
            parts.size == 1 && method == "GET" -> send(ex, 200, LinkJson.encodeToJsonElement(ListSerializer(DeviceStatus.serializer()),
                hub.devices.value.values.filter { it.connected && "ai" in it.capabilities }.sortedBy { it.name }))
            parts.size == 2 && parts[1] == "claim" && method == "POST" -> {
                val b = body()
                val id = b["id"]?.jsonPrimitive?.content ?: return send(ex, 400, err("missing id"))
                val v = brains.claim(id, b["score"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0)
                if (v.claims > 1) log(LogLevel.INFO, "Wake heard by ${v.claims} brains: ${v.winnerName} answers")
                send(ex, 200, LinkJson.encodeToJsonElement(WakeVerdict.serializer(), v))
            }
            else -> send(ex, 404, err("unknown brains endpoint (Javs are devices now: ai.tell / ai.ask through /client/clients/<uuid>/control)"))
        }
    }

    private fun login(ex: Req, remote: String) {
        val now = System.currentTimeMillis()
        if (now < lockedUntil) return send(ex, 429, err("too many failed logins, wait ${(lockedUntil - now) / 1000 + 1} s"))
        val pw = runCatching { LinkJson.parseToJsonElement(ex.body.decodeToString()).jsonObject["password"]!!.jsonPrimitive.content }.getOrNull()
        if (pw == null || !CapConfigFile.verify(pw, config().passwordHash)) {
            failures++
            if (failures >= 5) { lockedUntil = now + 60_000; failures = 0 }
            log(LogLevel.WARN, "Failed login from $remote")
            Thread.sleep(1_000)
            return send(ex, 401, err("wrong password"))
        }
        failures = 0
        tokens.entries.removeIf { it.value.expiresAt < now }
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        val expires = now + config().tokenHours * 3_600_000L
        tokens[token] = Session(expires, remote)
        log(LogLevel.INFO, "Client logged in from $remote")
        send(ex, 200, obj("token" to token, "expiresAt" to expires))
    }

    /**
     * A registered device logs in as a client without the password (owner: the password is only for pairing).
     * Step 1 `{uuid}` → `{nonce}`; step 2 `{uuid, nonce, mac}` with mac = Auth.mac(key, "client", uuid, nonce, "") → token.
     */
    private fun deviceLogin(ex: Req, remote: String) {
        val b = runCatching { LinkJson.parseToJsonElement(ex.body.decodeToString()).jsonObject }.getOrNull()
            ?: return send(ex, 400, err("JSON body: {\"uuid\":…} then {\"uuid\":…,\"nonce\":…,\"mac\":…}"))
        val uuid = b["uuid"]?.jsonPrimitive?.content?.lowercase().orEmpty()
        val now = System.currentTimeMillis()
        challenges.entries.removeIf { it.value.second < now }
        val nonce = b["nonce"]?.jsonPrimitive?.content
        if (nonce == null) {
            if (challenges.size > 1_000) return send(ex, 429, err("busy"))
            val n = jav.link.Auth.newNonce()
            challenges[n] = uuid to now + 30_000
            return send(ex, 200, obj("nonce" to n))
        }
        val ch = challenges.remove(nonce)
        val entry = config().devices[uuid]
        val mac = b["mac"]?.jsonPrimitive?.content.orEmpty()
        if (ch == null || ch.first != uuid || entry == null || !jav.link.Auth.equal(mac, jav.link.Auth.mac(entry.key, "client", uuid, nonce, ""))) {
            log(LogLevel.WARN, "Failed device login ($uuid) from $remote")
            Thread.sleep(500)
            return send(ex, 401, err(if (entry == null) "unknown device: pair it with the password first" else "device login refused"))
        }
        tokens.entries.removeIf { it.value.expiresAt < now }
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        val expires = now + config().tokenHours * 3_600_000L
        tokens[token] = Session(expires, remote, uuid)
        log(LogLevel.INFO, "${entry.name} logged in from $remote (device key)")
        send(ex, 200, obj("token" to token, "expiresAt" to expires))
    }

    private fun obj(vararg pairs: Pair<String, Any>): JsonObject = buildJsonObject {
        for ((k, v) in pairs) put(k, when (v) { is JsonElement -> v; is Boolean -> JsonPrimitive(v); is Number -> JsonPrimitive(v); else -> JsonPrimitive(v.toString()) })
    }

    private fun err(msg: String) = obj("ok" to false, "error" to msg)

    private fun send(ex: Req, code: Int, body: JsonElement) {
        ex.status = code
        ex.response = body.toString().toByteArray()
    }
}

/** One HTTP request as the handlers see it (whatever server runs underneath), and what they answer. */
class Req(
    val method: String,
    val path: String,
    val rawQuery: String,
    val remote: String,
    private val headers: (String) -> String?,
    val body: ByteArray,
) {
    fun header(name: String) = headers(name)
    var status: Int = 200
    var response: ByteArray? = null
}
