package jav.cap

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import jav.dcm.LogLevel
import jav.link.LinkException
import jav.link.LinkJson
import jav.link.TlsIdentity
import kotlinx.coroutines.runBlocking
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
) {
    private data class Session(val expiresAt: Long, val from: String)
    private val tokens = ConcurrentHashMap<String, Session>()
    /** Brains talking to each other, and the wake referee (BrainBus). */
    val brains = BrainBus()
    private val random = SecureRandom()
    @Volatile private var failures = 0
    @Volatile private var lockedUntil = 0L
    private var server: HttpsServer? = null

    val activeSessions get() = tokens.values.count { it.expiresAt > System.currentTimeMillis() }

    fun start(host: String, port: Int) {
        val s = HttpsServer.create(InetSocketAddress(host, port), 64)
        s.httpsConfigurator = HttpsConfigurator(identity.sslContext)
        s.executor = Executors.newVirtualThreadPerTaskExecutor()
        s.createContext("/") { ex -> runCatching { handle(ex) }.onFailure { runCatching { send(ex, 500, err(it.message ?: "error")) } }; ex.close() }
        s.start()
        server = s
        log(LogLevel.INFO, "Client API on https://$host:$port")
    }

    fun stop() { server?.stop(0) }

    private fun handle(ex: HttpExchange) {
        val path = ex.requestURI.path.trimEnd('/').ifEmpty { "/" }
        val method = ex.requestMethod
        val remote = ex.remoteAddress.address.hostAddress
        when {
            path == "/health" -> return send(ex, 200, obj("ok" to true, "id" to config().id, "version" to "0.1.0"))
            path == "/auth/login" && method == "POST" -> return login(ex, remote)
        }
        val token = ex.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ")?.trim()
        val session = token?.let { tokens[it] }
        if (session == null || session.expiresAt < System.currentTimeMillis()) {
            if (token != null) tokens.remove(token)
            return send(ex, 401, err("log in first: POST /auth/login {\"password\":…}, then Authorization: Bearer <token>"))
        }
        val parts = path.split('/').filter { it.isNotEmpty() }
        when {
            path == "/auth/logout" && method == "POST" -> { tokens.remove(token); send(ex, 200, obj("ok" to true)) }
            path == "/clients" && method == "GET" ->
                send(ex, 200, LinkJson.encodeToJsonElement(ListSerializer(DeviceStatus.serializer()), hub.devices.value.values.sortedBy { it.name }))
            path == "/unknown" && method == "GET" ->
                send(ex, 200, LinkJson.encodeToJsonElement(ListSerializer(UnknownDevice.serializer()), hub.unknown.value))
            parts.firstOrNull() == "brains" -> brainsApi(ex, parts, method)
            path == "/knowledge" && method == "GET" -> knowledge(ex, ex.requestURI.rawQuery.orEmpty()
                .split('&').firstOrNull { it.startsWith("hash=") }?.substringAfter('=')?.let { java.net.URLDecoder.decode(it, Charsets.UTF_8) }.orEmpty())
            parts.size == 2 && parts[0] == "clients" && method == "GET" -> {
                val d = hub.devices.value[parts[1].lowercase()] ?: return send(ex, 404, err("no device ${parts[1]} in cap.conf"))
                send(ex, 200, LinkJson.encodeToJsonElement(DeviceStatus.serializer(), d))
            }
            parts.size == 3 && parts[0] == "clients" && parts[2] == "capabilities" && method == "GET" ->
                control(ex, parts[1].lowercase(), "capabilities", JsonObject(emptyMap()), 15_000, remote)
            parts.size == 3 && parts[0] == "clients" && parts[2] == "control" && method == "POST" -> {
                val body = runCatching { LinkJson.parseToJsonElement(ex.requestBody.readBytes().decodeToString()).jsonObject }.getOrNull()
                    ?: return send(ex, 400, err("JSON body: {\"action\":\"…\",\"args\":{…}}"))
                val action = body["action"]?.jsonPrimitive?.content ?: return send(ex, 400, err("missing action"))
                val args = (body["args"] as? JsonObject) ?: JsonObject(emptyMap())
                val timeout = body["timeoutMs"]?.jsonPrimitive?.longOrNull ?: 60_000L
                control(ex, parts[1].lowercase(), action, args, timeout.coerceIn(1_000, 600_000), remote)
            }
            else -> send(ex, 404, err("unknown endpoint $method $path"))
        }
    }

    private fun control(ex: HttpExchange, uuid: String, action: String, args: JsonObject, timeoutMs: Long, remote: String) {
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
    private fun knowledge(ex: HttpExchange, clientHash: String) {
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
            ex.sendResponseHeaders(304, -1)
            return
        }
        send(ex, 200, k)
    }

    // ---- brains: presence, messages between them, who answers a shared wake word -------------------------

    private fun brainsApi(ex: HttpExchange, parts: List<String>, method: String) {
        fun body() = runCatching { LinkJson.parseToJsonElement(ex.requestBody.readBytes().decodeToString()).jsonObject }.getOrNull() ?: JsonObject(emptyMap())
        fun s(o: JsonObject, k: String) = o[k]?.jsonPrimitive?.content
        when {
            parts.size == 2 && parts[1] == "hello" && method == "POST" -> {
                val b = body()
                val id = s(b, "id") ?: return send(ex, 400, err("missing id"))
                val isNew = brains.online().none { it.id == id }
                val p = brains.hello(id, s(b, "name") ?: id, s(b, "device").orEmpty())
                if (isNew) log(LogLevel.INFO, "Brain online: ${p.name}")
                send(ex, 200, obj("ok" to true, "peers" to LinkJson.encodeToJsonElement(ListSerializer(BrainPeer.serializer()), brains.online())))
            }
            parts.size == 1 && method == "GET" ->
                send(ex, 200, LinkJson.encodeToJsonElement(ListSerializer(BrainPeer.serializer()), brains.online()))
            parts.size == 2 && parts[1] == "claim" && method == "POST" -> {
                val b = body()
                val id = s(b, "id") ?: return send(ex, 400, err("missing id"))
                val v = brains.claim(id, s(b, "score")?.toDoubleOrNull() ?: 0.0)
                if (v.claims > 1) log(LogLevel.INFO, "Wake heard by ${v.claims} brains: ${v.winnerName} answers")
                send(ex, 200, LinkJson.encodeToJsonElement(WakeVerdict.serializer(), v))
            }
            parts.size == 3 && parts[2] == "message" && method == "POST" -> {
                val b = body()
                val m = try { brains.send(s(b, "from") ?: return send(ex, 400, err("missing from")), parts[1], s(b, "text").orEmpty(), b["data"] as? JsonObject) }
                    catch (e: NoSuchElementException) { return send(ex, 404, err(e.message ?: "not online")) }
                    catch (e: IllegalArgumentException) { return send(ex, 400, err(e.message ?: "bad message")) }
                log(LogLevel.INFO, "Message ${m.fromName} → ${brains.online().firstOrNull { it.id == m.to }?.name ?: m.to}")
                send(ex, 200, obj("ok" to true, "id" to m.id))
            }
            parts.size == 3 && parts[2] == "inbox" && method == "GET" -> {
                val wait = ex.requestURI.rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("wait=") }?.substringAfter('=')?.toLongOrNull() ?: 25_000
                send(ex, 200, LinkJson.encodeToJsonElement(ListSerializer(BrainMessage.serializer()), brains.receive(parts[1], wait)))
            }
            else -> send(ex, 404, err("unknown brains endpoint"))
        }
    }

    private fun login(ex: HttpExchange, remote: String) {
        val now = System.currentTimeMillis()
        if (now < lockedUntil) return send(ex, 429, err("too many failed logins, wait ${(lockedUntil - now) / 1000 + 1} s"))
        val pw = runCatching { LinkJson.parseToJsonElement(ex.requestBody.readBytes().decodeToString()).jsonObject["password"]!!.jsonPrimitive.content }.getOrNull()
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

    private fun obj(vararg pairs: Pair<String, Any>): JsonObject = buildJsonObject {
        for ((k, v) in pairs) put(k, when (v) { is JsonElement -> v; is Boolean -> JsonPrimitive(v); is Number -> JsonPrimitive(v); else -> JsonPrimitive(v.toString()) })
    }

    private fun err(msg: String) = obj("ok" to false, "error" to msg)

    private fun send(ex: HttpExchange, code: Int, body: JsonElement) {
        val bytes = body.toString().toByteArray()
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }
}
