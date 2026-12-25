package jav.cap

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import jav.dcm.LogLevel
import jav.dcm.debugui.DebugTabs
import jav.link.TlsIdentity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import java.io.File

private val Ok = Color(0xFF3DDC84)
private val Off = Color(0xFF7A8290)
private val Warn = Color(0xFFFFB300)
private val Bad = Color(0xFFFF5370)

@Composable
fun CapDebugScreen(hub: DeviceHub, log: CapLog, config: StateFlow<CapConfig>, identity: TlsIdentity, file: File, api: ClientApi) {
    val devices by hub.devices.collectAsState()
    val unknown by hub.unknown.collectAsState()
    val entries by log.entries.collectAsState()
    val c by config.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(1_000); now = System.currentTimeMillis() } }

    MaterialTheme(colorScheme = darkColorScheme()) {
        Surface(Modifier.fillMaxSize()) {
            DebugTabs(
                dashboard = {
                    item {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp)) {
                                val on = devices.values.count { it.connected }
                                Text("$on / ${devices.size} devices connected", fontWeight = FontWeight.Bold, fontSize = 22.sp, color = if (on > 0) Ok else Off)
                                Spacer(Modifier.height(4.dp))
                                Kv("clients", "https://${c.clientHost}:${c.clientPort} · ${api.activeSessions} session(s)")
                                Kv("devices", "tls://${c.deviceHost}:${c.devicePort}")
                            }
                        }
                    }
                    if (devices.isEmpty()) item { Text("No devices in ${file.name} yet. Paste a device's [uuid] block there; it's re-read on save.", color = Color.Gray, fontSize = 13.sp) }
                    items(devices.values.sortedBy { it.name }, key = { it.uuid }) { DeviceCard(it, now) }
                    if (unknown.isNotEmpty()) {
                        item { Text("Unknown devices (not in cap.conf)", style = MaterialTheme.typography.titleSmall, color = Warn) }
                        items(unknown) { u -> Kv(u.uuid.take(8), "${u.name ?: "?"} · ${u.platform ?: "?"} · ${u.remote} · ${ago(now - u.time)}", Warn) }
                    }
                },
                settings = {
                    item {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("Proxy", style = MaterialTheme.typography.titleSmall)
                                Kv("id", c.id); Kv("config", file.absolutePath)
                                Kv("clients", "${c.clientHost}:${c.clientPort}"); Kv("devices", "${c.deviceHost}:${c.devicePort}")
                                Kv("tokens", "${c.tokenHours} h")
                                SelectionContainer { Kv("TLS", identity.fingerprint) }
                                Text("Edit ${file.name} to add devices or change ports (ports need a restart). Clients: log in with the password, then Bearer token.",
                                    fontSize = 12.sp, color = Color.Gray)
                                c.warnings.forEach { Text(it, fontSize = 12.sp, color = Warn) }
                            }
                        }
                    }
                },
                logs = {
                    items(entries.asReversed()) { e ->
                        val color = when (e.level) { LogLevel.DEBUG -> Color.Gray; LogLevel.INFO -> Color.White; LogLevel.WARN -> Warn; LogLevel.ERROR -> Bad }
                        Text("${hms(e.time)}  ${e.message}", color = color, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    }
                },
            )
        }
    }
}

@Composable
private fun DeviceCard(d: DeviceStatus, now: Long) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(12.dp).clip(CircleShape).background(if (d.connected) Ok else Off))
                Spacer(Modifier.width(8.dp))
                Text(d.name, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(8.dp))
                Text(d.platform ?: "", fontSize = 12.sp, color = Color.Gray)
                Spacer(Modifier.weight(1f))
                Text(if (d.connected) "since ${ago(now - (d.since ?: now))}" else "offline", fontSize = 12.sp, color = if (d.connected) Ok else Off)
            }
            Kv("uuid", d.uuid)
            Kv("link", if (d.connected) "${d.remote} · ${if (d.dialedByDevice == true) "device dialed" else "proxy dialed"}"
                       else d.host?.let { "dials $it:${d.port}" } ?: "waits for the device")
            if (d.capabilities.isNotEmpty()) Kv("caps", d.capabilities.joinToString(" "))
            if (!d.connected) d.lastError?.let { Kv("last", it, Warn) }
        }
    }
}

@Composable
private fun Kv(k: String, v: String, color: Color = Color.Unspecified) {
    Row {
        Text(k, Modifier.width(64.dp), fontSize = 12.sp, color = Color.Gray)
        Text(v, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = color)
    }
}

private fun ago(ms: Long) = when {
    ms < 60_000 -> "${ms / 1000} s"
    ms < 3_600_000 -> "${ms / 60_000} min"
    else -> "${ms / 3_600_000} h ${ms / 60_000 % 60} min"
}

private fun hms(t: Long): String {
    val d = t % 86_400_000
    return "%02d:%02d:%02d UTC".format(d / 3_600_000, d / 60_000 % 60, d / 1000 % 60)
}
