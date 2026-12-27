package jav.cap

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import jav.dcm.LogLevel
import jav.link.TlsIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File
import kotlin.system.exitProcess

private const val USAGE = """
Jav CAP (client access proxy): one HTTPS API for clients, encrypted links to every registered device (DCM).

  --debug-ui           open the realtime debug window
  --config <file>      cap.conf (default: ./cap.conf; created with a new password on first start)
  --verbose            print debug log lines too
  --update             install the latest GitHub release over this one, then exit (private repo: GH_TOKEN or gh)
  --version            print the version and exit
  --render-png <file>  after 4 s, render the debug UI offscreen to a PNG and exit
"""

fun main(args: Array<String>) {
    val opts = parseArgs(args)
    if ("help" in opts) { println(USAGE.trimIndent()); return }
    val version = System.getProperty("jav.version") ?: "dev"
    if ("version" in opts) { println(version); return }
    if ("update" in opts) {
        try { jav.link.SelfUpdate.run("Codrax/Jav-CAP", version) } catch (e: Exception) { println("Update failed: ${e.message}"); exitProcess(1) }
        return
    }
    val log = CapLog().apply { verbose = "verbose" in opts }

    val file = File(opts["config"] ?: "cap.conf").absoluteFile
    val (initial, newPassword) = CapConfigFile.load(file)
    val config = MutableStateFlow(initial)
    val identity = TlsIdentity.loadOrCreate(File(file.parentFile, "cap-tls.p12"), "jav-cap ${initial.id}")

    log.add(LogLevel.INFO, "Jav CAP ${initial.id} · config $file")
    log.add(LogLevel.INFO, "TLS fingerprint ${identity.fingerprint}")
    if (newPassword != null) {
        println("\n  New client password (shown once; only its hash is stored in ${file.name}):\n\n      $newPassword\n")
        log.add(LogLevel.WARN, "Generated a new client password (printed on stdout)")
    }
    initial.warnings.forEach { log.add(LogLevel.WARN, "cap.conf $it") }

    val hub = DeviceHub(identity, log::add)
    // The notification bucket (owner): what the email / Matrix modules push, for the brains' recaps.
    val notes = NotificationBucket(File(file.parentFile, "cap-notifications.json"))
    hub.onNotification = { uuid, name, data ->
        notes.add(uuid, name, data)?.let { log.add(LogLevel.INFO, "notification from $name: ${it.title}") }
    }
    hub.start(initial)
    val api = ClientApi(identity, hub, { config.value }, log::add, File(file.parentFile, "cap-audit.log"),
        register = { uuid, name, key ->
            CapRegister.register(file, uuid, name, key).also { r ->
                // Applied now, not at the next 2 s check: the device dials again right after registering.
                if (r != "known") CapConfigFile.load(file).first.let { c -> config.value = c; hub.apply(c) }
            }
        },
        unregister = { uuid ->
            CapRegister.unregister(file, uuid).also { if (it) CapConfigFile.load(file).first.let { c -> config.value = c; hub.apply(c) } }
        },
        notes = notes,
    )
    api.start(initial.host, initial.port)
    log.add(LogLevel.INFO, "${initial.devices.size} device(s) in cap.conf")

    // Re-read cap.conf when it changes, so devices can be added without a restart.
    CoroutineScope(Dispatchers.IO).launch {
        var stamp = file.lastModified()
        while (true) {
            delay(2_000)
            if (file.lastModified() != stamp) {
                stamp = file.lastModified()
                runCatching { CapConfigFile.load(file).first }
                    .onSuccess { c -> config.value = c; hub.apply(c); c.warnings.forEach { log.add(LogLevel.WARN, "cap.conf $it") } }
                    .onFailure { log.add(LogLevel.ERROR, "cap.conf: ${it.message}") }
                stamp = file.lastModified()
            }
        }
    }
    Runtime.getRuntime().addShutdownHook(Thread { api.stop(); hub.close() })

    opts["render-png"]?.let { out ->
        Thread.sleep(4_000)
        val scene = androidx.compose.ui.ImageComposeScene(760, 1000, androidx.compose.ui.unit.Density(1f)) {
            CapDebugScreen(hub, log, config, identity, file, api)
        }
        scene.render(0)
        val img = scene.render(1_000_000_000)
        File(out).writeBytes(img.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)!!.bytes)
        println("Rendered $out")
        exitProcess(0)
    }

    // Release builds don't open the debug window (house rule): their launcher sets jav.release.
    if ("debug-ui" in opts && System.getProperty("jav.release") == "true") println("This is a release build: no debug window (--debug-ui ignored).")
    if ("debug-ui" in opts && System.getProperty("jav.release") != "true") {
        application {
            Window(onCloseRequest = ::exitApplication, title = "Jav · CAP · debug", state = rememberWindowState(width = 820.dp, height = 980.dp)) {
                CapDebugScreen(hub, log, config, identity, file, api)
            }
        }
        exitProcess(0)
    } else Thread.currentThread().join()
}

private fun parseArgs(args: Array<String>): Map<String, String> {
    val flags = setOf("debug-ui", "help", "update", "version", "verbose")
    val out = mutableMapOf<String, String>()
    var i = 0
    while (i < args.size) {
        val a = args[i].removePrefix("--")
        if (a in flags || a == "h") { out[if (a == "h") "help" else a] = ""; i++ } else { out[a] = args.getOrElse(i + 1) { "" }; i += 2 }
    }
    return out
}
