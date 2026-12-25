package jav.cap

import jav.link.Auth
import jav.link.Frame
import jav.link.Link
import jav.link.LocalSide
import jav.link.TlsIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class DeviceWebSocketTest {
    private val dir: File = Files.createTempDirectory("jav-cap").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @AfterTest fun cleanup() { scope.cancel(); dir.deleteRecursively() }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    @Test fun deviceOverWebSocketAndClientPaths() = runBlocking {
        val identity = TlsIdentity.loadOrCreate(File(dir, "cap.p12"), "cap")
        val syncId = TlsIdentity.loadOrCreate(File(dir, "sync.p12"), "sync")
        val uuid = Auth.newUuid().lowercase(); val key = Auth.newKey()
        val clientPort = freePort(); val devicePort = freePort()
        val config = CapConfig("cap-1", CapConfigFile.hash("pw"), "127.0.0.1", clientPort, "127.0.0.1", 0,
            devices = mapOf(uuid to DeviceEntry(uuid, "sync", null, 0, key)))
        val hub = DeviceHub(identity) { _, _ -> }
        hub.start(config)
        val api = ClientApi(identity, hub, { config }, { _, _ -> }, null)
        api.start("127.0.0.1", clientPort)

        // The sync server: links to the proxy like a device, offers "knowledge".
        val asked = AtomicInteger()
        var version = "h1"
        var link: Link? = null
        withTimeout(10_000) {
            while (link == null) {
                link = runCatching {
                    val (ch, fp) = jav.link.WebSocketDial.connect("127.0.0.1", clientPort)
                    Link.handshake(ch, fp, LocalSide.Device(uuid, "sync", "jvm", listOf("knowledge"), key), dialedByDevice = true)
                }.getOrNull()
                if (link == null) delay(100)
            }
        }
        link!!.start(scope, onRequest = { f: Frame ->
            asked.incrementAndGet()
            val have = f.args?.get("hash")?.jsonPrimitive?.content
            Frame("res", ok = true, data = if (have == version) buildJsonObject { put("unchanged", JsonPrimitive(true)) }
                else buildJsonObject {
                    put("hash", JsonPrimitive(version)); put("personality", JsonPrimitive("Dry humour."))
                    put("facts", JsonArray(listOf(JsonPrimitive("The owner's name is Codrut."))))
                })
        })
        withTimeout(5_000) { while (hub.devices.value[uuid]?.connected != true) delay(20) }

        System.setProperty("jdk.internal.httpclient.disableHostnameVerification", "true")   // self-signed, no SAN
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }
        val http = HttpClient.newBuilder().sslContext(SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustAll), null) }).build()
        val base = "https://127.0.0.1:$clientPort"
        val token = Json.parseToJsonElement(http.send(HttpRequest.newBuilder(URI("$base/client/auth/login"))
            .POST(HttpRequest.BodyPublishers.ofString("""{"password":"pw"}""")).build(), HttpResponse.BodyHandlers.ofString()).body())
            .jsonObject["token"]!!.jsonPrimitive.content
        fun get(hash: String) = http.send(HttpRequest.newBuilder(URI("$base/client/knowledge?hash=$hash")).header("Authorization", "Bearer $token").build(),
            HttpResponse.BodyHandlers.ofString())

        val first = get("")
        assertEquals(200, first.statusCode())
        assertEquals("h1", Json.parseToJsonElement(first.body()).jsonObject["hash"]!!.jsonPrimitive.content)
        assertEquals(304, get("h1").statusCode())
        assertEquals(1, asked.get(), "within 3 s the proxy answers from its copy")

        version = "h2"
        delay(3_100)
        assertEquals(200, get("h1").statusCode(), "changed on the sync server → full copy")
        assertEquals(2, asked.get())
        delay(3_100)
        assertEquals(304, get("h2").statusCode())
        assertEquals(3, asked.get())

        api.stop(); hub.close()
    }
}
