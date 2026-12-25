package jav.cap

import jav.dcm.LogEntry
import jav.dcm.LogLevel
import jav.link.Frame
import jav.link.Link
import jav.link.LinkException
import jav.link.LocalSide
import jav.link.TlsIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLSocket

@Serializable
data class DeviceStatus(
    val uuid: String,
    val name: String,
    val host: String? = null,
    val port: Int? = null,
    val connected: Boolean = false,
    /** What the device calls itself. */
    val deviceName: String? = null,
    val platform: String? = null,
    /** Enabled + available capabilities, as the device announced them. */
    val capabilities: List<String> = emptyList(),
    val remote: String? = null,
    val dialedByDevice: Boolean? = null,
    val since: Long? = null,
    val lastSeen: Long? = null,
    val lastError: String? = null,
)

@Serializable
data class UnknownDevice(val uuid: String, val name: String?, val platform: String?, val remote: String, val time: Long)

/** Keeps one link per configured device, whoever dials. */
class DeviceHub(private val identity: TlsIdentity, private val log: (LogLevel, String) -> Unit) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val links = ConcurrentHashMap<String, Link>()
    private val dialers = ConcurrentHashMap<String, Pair<DeviceEntry, Job>>()
    @Volatile private var config: CapConfig? = null
    private var listener: ServerSocket? = null

    private val _devices = MutableStateFlow<Map<String, DeviceStatus>>(emptyMap())
    val devices: StateFlow<Map<String, DeviceStatus>> = _devices.asStateFlow()
    private val _unknown = MutableStateFlow<List<UnknownDevice>>(emptyList())
    /** Devices that tried to connect but aren't in cap.conf (newest first): handy for pairing. */
    val unknown: StateFlow<List<UnknownDevice>> = _unknown.asStateFlow()

    fun start(c: CapConfig) {
        apply(c)
        // The old separate device port (raw TLS). 0 = off: devices use wss://proxy:<client port>/device.
        if (c.devicePort > 0) scope.launch(Dispatchers.IO) { listen(c.deviceHost, c.devicePort) }
    }

    /** New or reloaded config: start/stop dialers, drop links of removed devices or changed keys. */
    @Synchronized
    fun apply(c: CapConfig) {
        val old = config
        config = c
        for ((uuid, l) in links) {
            val e = c.devices[uuid]
            if (e == null || e.key != old?.devices?.get(uuid)?.key) { l.close(if (e == null) "removed from cap.conf" else "key changed"); links.remove(uuid) }
        }
        for ((uuid, d) in dialers) {
            val e = c.devices[uuid]
            if (e == null || e.host != d.first.host || e.port != d.first.port) { d.second.cancel(); dialers.remove(uuid) }
        }
        for (e in c.devices.values) if (e.host != null && !dialers.containsKey(e.uuid)) dialers[e.uuid] = e to scope.launch { dialLoop(e) }
        _devices.update { cur ->
            c.devices.values.associate { e ->
                e.uuid to (cur[e.uuid] ?: DeviceStatus(e.uuid, e.name)).copy(name = e.name, host = e.host, port = e.host?.let { e.port })
            }
        }
        if (old != null) log(LogLevel.INFO, "cap.conf reloaded: ${c.devices.size} device(s)")
    }


    fun link(uuid: String): Link? = links[uuid]?.takeIf { it.isOpen }

    /** Sends a request to a device. */
    suspend fun request(uuid: String, action: String, args: JsonObject, timeoutMs: Long): Frame {
        val l = link(uuid) ?: throw LinkException("device not connected")
        val res = l.request(action, args, timeoutMs)
        status(uuid) { it.copy(lastSeen = System.currentTimeMillis()) }
        return res
    }

    private fun proxySide(expect: String?, remote: String) = LocalSide.Proxy(
        config!!.id,
        keyFor = { hello ->
            val key = config?.devices?.get(hello.uuid?.lowercase())?.key
            if (key == null && hello.uuid != null) {
                val u = UnknownDevice(hello.uuid!!, hello.name, hello.platform, remote, System.currentTimeMillis())
                val seen = _unknown.value.firstOrNull { it.uuid == u.uuid }
                _unknown.update { (listOf(u) + it.filter { o -> o.uuid != u.uuid }).take(20) }
                if (seen == null || u.time - seen.time > 600_000) log(LogLevel.WARN, "Unknown device ${hello.uuid} (${hello.name}, ${hello.platform}) from $remote: add it to cap.conf to manage it")
            }
            key
        },
        expectUuid = expect,
    )

    private suspend fun listen(host: String, port: Int) {
        val server = try { identity.serverSocket(host, port) } catch (e: Exception) {
            log(LogLevel.ERROR, "Can't listen for devices on $host:$port: ${e.message}"); return
        }
        listener = server
        log(LogLevel.INFO, "Listening for devices on $host:$port")
        while (scope.isActive && !server.isClosed) {
            val s = try { server.accept() as SSLSocket } catch (e: Exception) { break }
            scope.launch {
                val remote = s.remoteSocketAddress.toString().removePrefix("/")
                try {
                    adopt(Link.handshake(s, identity.fingerprint, proxySide(null, remote), dialedByDevice = true))
                } catch (e: CancellationException) { throw e
                } catch (e: Exception) { log(LogLevel.DEBUG, "Device connection from $remote refused: ${e.message}") }
            }
        }
    }

    /** A device that dialed the HTTPS port: its WebSocket at /device, as a channel. Returns when the link is set up (or refused). */
    suspend fun acceptChannel(ch: jav.link.FrameChannel) {
        try {
            adopt(Link.handshake(ch, identity.fingerprint, proxySide(null, ch.remoteAddress), dialedByDevice = true))
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { log(LogLevel.DEBUG, "Device WebSocket from ${ch.remoteAddress} refused: ${e.message}") }
    }

    private suspend fun dialLoop(e: DeviceEntry) {
        var backoff = 2_000L
        var lastLogged: String? = null
        while (scope.isActive) {
            if (link(e.uuid) != null) { delay(5_000); continue }
            try {
                val (sock, fp) = withContext(Dispatchers.IO) { identity.connect(e.host!!, e.port) }
                adopt(Link.handshake(sock, fp, proxySide(e.uuid, "${e.host}:${e.port}"), dialedByDevice = false))
                backoff = 2_000L; lastLogged = null
            } catch (ex: CancellationException) { throw ex
            } catch (ex: Exception) {
                val msg = "dial ${e.host}:${e.port}: ${ex.message}"
                status(e.uuid) { it.copy(lastError = msg) }
                if (msg != lastLogged) { log(LogLevel.DEBUG, "${e.name}: can't connect ($msg)"); lastLogged = msg }
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(30_000L)
            }
        }
    }

    @Synchronized
    private fun adopt(l: Link) {
        val uuid = l.peer.uuid!!.lowercase()
        val cur = links[uuid]
        if (!Link.replaces(l, cur)) { l.close("duplicate"); return }
        links[uuid] = l
        cur?.close("replaced by a newer link")
        l.start(scope,
            onEvent = { f ->
                status(uuid) { it.copy(lastSeen = System.currentTimeMillis()) }
                if (f.action == "capabilities") {
                    val active = runCatching { f.data!!["active"]!!.jsonArray.map { it.jsonPrimitive.content } }.getOrNull()
                    if (active != null) { status(uuid) { it.copy(capabilities = active) }; log(LogLevel.INFO, "${name(uuid)} capabilities: ${active.joinToString()}") }
                }
            },
            onClosed = { closed, reason ->
                if (links.remove(uuid, closed)) {
                    status(uuid) { it.copy(connected = false, lastError = reason) }
                    log(LogLevel.WARN, "${name(uuid)} disconnected: $reason")
                }
            })
        status(uuid) {
            it.copy(connected = true, deviceName = l.peer.name, platform = l.peer.platform, capabilities = l.peer.caps.orEmpty(),
                remote = l.remoteAddress, dialedByDevice = l.dialedByDevice, since = System.currentTimeMillis(),
                lastSeen = System.currentTimeMillis(), lastError = null)
        }
        log(LogLevel.INFO, "${name(uuid)} connected (${l.peer.platform}, ${l.remoteAddress}, ${if (l.dialedByDevice) "device dialed" else "proxy dialed"}) · ${l.peer.caps.orEmpty().joinToString()}")
    }

    private fun name(uuid: String) = config?.devices?.get(uuid)?.name ?: uuid.take(8)

    private fun status(uuid: String, f: (DeviceStatus) -> DeviceStatus) =
        _devices.update { m -> m[uuid]?.let { m + (uuid to f(it)) } ?: m }

    fun close() {
        runCatching { listener?.close() }
        links.values.forEach { it.close("proxy stopping") }
        scope.coroutineContext[Job]?.cancel()
    }
}

class CapLog {
    private val _log = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _log.asStateFlow()
    var verbose = false
    fun add(level: LogLevel, message: String) {
        val e = LogEntry(System.currentTimeMillis(), level, message)
        _log.update { (it + e).takeLast(500) }
        if (level != LogLevel.DEBUG || verbose) println("${java.time.LocalTime.now().toString().take(12)} ${level.name.padEnd(5)} $message")
    }
}
