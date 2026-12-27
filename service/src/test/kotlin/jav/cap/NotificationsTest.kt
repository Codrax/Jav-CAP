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

class NotificationsTest {
    private val dir: File = Files.createTempDirectory("jav-cap").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @AfterTest fun cleanup() { scope.cancel(); dir.deleteRecursively() }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    // Owner: "the email client, matrix client can push to the notification stack when something new happens".
    @Test fun devicesPushNotifications() = runBlocking {
        val identity = TlsIdentity.loadOrCreate(File(dir, "cap.p12"), "cap")
        val uuid = Auth.newUuid().lowercase(); val key = Auth.newKey()
        val port = freePort()
        val config = CapConfig("cap-1", CapConfigFile.hash("pw"), "127.0.0.1", port,
            devices = mapOf(uuid to DeviceEntry(uuid, "mail", null, 0, key)))
        val hub = DeviceHub(identity) { _, _ -> }
        val notes = NotificationBucket(File(dir, "cap-notifications.json"))
        hub.onNotification = { u, n, d -> notes.add(u, n, d) }
        hub.start(config)
        val api = ClientApi(identity, hub, { config }, { _, _ -> }, null, notes = notes)
        api.start("127.0.0.1", port)
        var link: Link? = null
        withTimeout(10_000) {
            while (link == null) {
                link = runCatching {
                    val (ch, fp) = jav.link.WebSocketDial.connect("127.0.0.1", port)
                    Link.handshake(ch, fp, LocalSide.Device(uuid, "mail", "jvm", listOf("email"), key), dialedByDevice = true)
                }.getOrNull()
                if (link == null) delay(100)
            }
        }
        link!!.start(scope, onRequest = { Frame("res", ok = true) })
        withTimeout(5_000) { while (hub.devices.value[uuid]?.connected != true) delay(20) }
        fun note(title: String, k: String) = buildJsonObject { put("source", JsonPrimitive("email")); put("title", JsonPrimitive(title)); put("key", JsonPrimitive(k)) }
        link!!.event("notification", note("New email from Ana", "m1"))
        link!!.event("notification", note("New email from Ana", "m1"))   // the same one again: kept once
        link!!.event("notification", note("New email from Bob", "m2"))
        withTimeout(5_000) { while (notes.last < 2) delay(20) }

        System.setProperty("jdk.internal.httpclient.disableHostnameVerification", "true")
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }
        val http = HttpClient.newBuilder().sslContext(SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustAll), null) }).build()
        val base = "https://127.0.0.1:$port/client"
        val token = Json.parseToJsonElement(http.send(HttpRequest.newBuilder(URI("$base/auth/login"))
            .POST(HttpRequest.BodyPublishers.ofString("""{"password":"pw"}""")).build(), HttpResponse.BodyHandlers.ofString()).body())
            .jsonObject["token"]!!.jsonPrimitive.content
        fun get(q: String) = Json.parseToJsonElement(http.send(HttpRequest.newBuilder(URI("$base/notifications$q")).header("Authorization", "Bearer $token").build(),
            HttpResponse.BodyHandlers.ofString()).body()).jsonObject
        val all = get("")
        val items = all["items"] as JsonArray
        assertEquals(listOf("New email from Ana", "New email from Bob"), items.map { it.jsonObject["title"]!!.jsonPrimitive.content })
        assertEquals("mail", items[0].jsonObject["deviceName"]!!.jsonPrimitive.content)
        assertEquals(1, (get("?since=1")["items"] as JsonArray).size)
        http.send(HttpRequest.newBuilder(URI("$base/notifications/clear")).header("Authorization", "Bearer $token")
            .POST(HttpRequest.BodyPublishers.ofString("""{"upTo":1}""")).build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(1, (get("")["items"] as JsonArray).size)
        assertEquals(1, NotificationBucket(File(dir, "cap-notifications.json")).list().size, "kept across a restart")
        api.stop(); hub.close()
    }
}
