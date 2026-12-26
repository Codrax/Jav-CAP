package jav.cap

import jav.dcm.Ini
import jav.link.Auth
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** One `[uuid]` section of cap.conf. */
data class DeviceEntry(val uuid: String, val name: String, val host: String?, val port: Int, val key: String)

data class CapConfig(
    val id: String,
    val passwordHash: String,
    /** The one address everything connects to: clients (HTTPS API) and devices (wss://…/device). */
    val host: String = "0.0.0.0",
    val port: Int = 7720,
    val tokenHours: Int = 12,
    /**
     * A TLS front's certificate (PEM, e.g. /etc/letsencrypt/live/<site>/fullchain.pem) when nginx or similar ends TLS
     * in front of the proxy: devices then see that certificate, and their login is checked against it too. Read at
     * every login, so renewals need nothing. Only the certificate, never the key.
     */
    val frontCert: String = "",
    val devices: Map<String, DeviceEntry> = emptyMap(),
    /** Config problems worth showing (bad uuid, missing key…). */
    val warnings: List<String> = emptyList(),
)

/**
 * cap.conf: INI. `[cap]` = the proxy itself; every other section is a device, named by its uuid:
 *
 *   [173a2b1c-…]
 *   name=Desktop
 *   host=192.168.1.205   (optional: the proxy connects to the device)
 *   port=7730            (optional)
 *   key=…
 *
 * A plain `password=` in [cap] is replaced by `password_hash=` on load. Without either, one is generated and printed once.
 */
object CapConfigFile {
    const val DEFAULT_DEVICE_PORT = 7730

    /** Returns the config, plus a newly generated password if one had to be made (show it once). */
    fun load(file: File): Pair<CapConfig, String?> {
        var newPassword: String? = null
        if (!file.isFile) {
            newPassword = randomPassword()
            file.absoluteFile.parentFile?.mkdirs()
            file.writeText(template(Auth.newUuid(), hash(newPassword)))
        }
        var text = file.readText()
        var ini = Ini.parse(text)
        val plain = ini["cap"]?.get("password")
        if (!plain.isNullOrEmpty() || ini["cap"]?.get("password_hash").isNullOrEmpty()) {
            val pw = plain?.ifEmpty { null } ?: randomPassword().also { newPassword = it }
            text = replaceCapKey(text, "password", null)
            text = replaceCapKey(text, "password_hash", hash(pw))
            file.writeText(text)
            ini = Ini.parse(text)
        }
        val c = ini["cap"].orEmpty()
        val warnings = mutableListOf<String>()
        val devices = ini.filterKeys { it != "cap" && it.isNotEmpty() }.mapNotNull { (uuid, d) ->
            when {
                !Auth.isUuid(uuid) -> { warnings += "[$uuid]: not a uuid, ignored"; null }
                d["key"].isNullOrBlank() -> { warnings += "[$uuid]: no key=, ignored"; null }
                else -> DeviceEntry(uuid.lowercase(), d["name"]?.ifBlank { null } ?: uuid.take(8), d["host"]?.ifBlank { null },
                    d["port"]?.toIntOrNull() ?: DEFAULT_DEVICE_PORT, d["key"]!!)
            }
        }.associateBy { it.uuid }
        return CapConfig(
            id = c["id"]?.ifBlank { null } ?: "cap",
            passwordHash = c["password_hash"]!!,
            // host/port (owner: no client_/device_ prefixes); client_host/client_port are read from older files.
            host = (c["host"] ?: c["client_host"])?.ifBlank { null } ?: "0.0.0.0",
            port = (c["port"] ?: c["client_port"])?.toIntOrNull() ?: 7720,
            tokenHours = c["token_hours"]?.toIntOrNull() ?: 12,
            frontCert = c["front_cert"]?.trim().orEmpty(),
            devices = devices, warnings = warnings,
        ) to newPassword
    }

    private fun template(id: String, passwordHash: String) = """
        |# Jav client access proxy (CAP).
        |#
        |# [cap] is the proxy itself. Clients log in with the password (POST /auth/login) and get an expiring token.
        |# To change the password: write password=<new one> here; on the next start it's replaced by its hash.
        |[cap]
        |id=$id
        |password_hash=$passwordHash
        |# Where clients (the AI brain, apps: HTTPS) and devices (wss://…/device) connect:
        |host=0.0.0.0
        |port=7720
        |token_hours=12
        |# Behind nginx (or another TLS front) with its own certificate: its address (fetched, must be valid for the
        |# name) or the certificate's file, e.g.
        |#front_cert=https://jav.example.com
        |#front_cert=/etc/letsencrypt/live/example.com/fullchain.pem
        |
        |# Devices. One section per device, named by its uuid (the DCM shows its own block to paste here).
        |# host/port are optional: with them, the proxy connects to the device; without, it waits for the device.
        |# This file is re-read when it changes.
        |#
        |# [00000000-0000-0000-0000-000000000000]
        |# name=Desktop
        |# host=192.168.1.10
        |# port=7730
        |# key=...
        |""".trimMargin()

    private fun replaceCapKey(text: String, key: String, value: String?): String {
        val lines = text.lines().toMutableList()
        var section = ""
        var capEnd = -1
        for ((i, raw) in lines.withIndex()) {
            val l = raw.trim()
            if (l.startsWith("[") && l.endsWith("]")) { if (section == "cap") break; section = l.drop(1).dropLast(1).trim(); if (section == "cap") capEnd = i + 1; continue }
            if (section == "cap") {
                if (l.isNotEmpty() && !l.startsWith("#")) capEnd = i + 1
                if (l.substringBefore('=').trim() == key) {
                    if (value == null) lines.removeAt(i) else lines[i] = "$key=$value"
                    return lines.joinToString("\n")
                }
            }
        }
        if (value == null) return text
        if (capEnd < 0) { lines.add(0, "[cap]"); capEnd = 1 }
        lines.add(capEnd, "$key=$value")
        return lines.joinToString("\n")
    }

    private val random = SecureRandom()
    private fun b64(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    fun randomPassword(): String = b64(ByteArray(15).also(random::nextBytes))

    private const val ITER = 210_000
    fun hash(password: String, salt: ByteArray = ByteArray(16).also(random::nextBytes), iter: Int = ITER): String {
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val h = f.generateSecret(PBEKeySpec(password.toCharArray(), salt, iter, 256)).encoded
        return "pbkdf2-sha256$$iter$${b64(salt)}$${b64(h)}"
    }

    fun verify(password: String, stored: String): Boolean {
        val p = stored.split('$')
        if (p.size != 4 || p[0] != "pbkdf2-sha256") return false
        val salt = Base64.getUrlDecoder().decode(p[2])
        return Auth.equal(hash(password, salt, p[1].toInt()), stored)
    }
}

/**
 * Registration by a logged-in client (owner: "if you have the password, you should be able to register yourself"):
 * adds `[uuid] name key` to cap.conf, or updates the name/key of an existing entry (its host/port lines stay).
 * Returns "added" | "updated" | "known". Comments and everything else in the file are kept.
 */
object CapRegister {
    @Synchronized
    fun register(file: File, uuid: String, name: String, key: String): String {
        require(jav.link.Auth.isUuid(uuid)) { "bad uuid" }
        require(key.isNotBlank() && key.none { it.isWhitespace() } && key.length <= 200) { "bad key" }
        val cleanName = name.replace(Regex("[\\r\\n\\[\\]]"), " ").trim().take(80).ifEmpty { uuid.take(8) }
        val lines = file.readLines().toMutableList()
        val head = lines.indexOfFirst { it.trim().equals("[$uuid]", ignoreCase = true) }
        if (head < 0) {
            if (lines.isNotEmpty() && lines.last().isNotBlank()) lines += ""
            lines += listOf("# registered by a client (${java.time.LocalDate.now()})", "[${uuid.lowercase()}]", "name=$cleanName", "key=$key")
            file.writeText(lines.joinToString("\n", postfix = "\n"))
            return "added"
        }
        val end = (head + 1 until lines.size).firstOrNull { lines[it].trim().startsWith("[") } ?: lines.size
        val section = head + 1 until end
        val keyAt = section.firstOrNull { lines[it].trim().startsWith("key=") }
        val nameAt = section.firstOrNull { lines[it].trim().startsWith("name=") }
        if (keyAt != null && lines[keyAt].trim().removePrefix("key=") == key && nameAt != null && lines[nameAt].trim().removePrefix("name=") == cleanName) return "known"
        if (keyAt != null) lines[keyAt] = "key=$key" else lines.add(head + 1, "key=$key")
        if (nameAt != null) lines[nameAt] = "name=$cleanName" else lines.add(head + 1, "name=$cleanName")
        file.writeText(lines.joinToString("\n", postfix = "\n"))
        return "updated"
    }

    /**
     * Removes a device's `[uuid]` section from cap.conf (owner: manage the proxy's clients from Javy), with the
     * "# registered by a client" line right above it. Other comments stay. False = it wasn't there.
     */
    @Synchronized
    fun unregister(file: File, uuid: String): Boolean {
        require(jav.link.Auth.isUuid(uuid)) { "bad uuid" }
        val lines = file.readLines().toMutableList()
        val head = lines.indexOfFirst { it.trim().equals("[$uuid]", ignoreCase = true) }
        if (head < 0) return false
        val end = (head + 1 until lines.size).firstOrNull { lines[it].trim().startsWith("[") } ?: lines.size
        var from = head
        if (from > 0 && lines[from - 1].trim().startsWith("# registered by a client")) from--
        // Blank lines at the end of the section stay between the neighbours, one of them is enough.
        var to = end
        while (to > head + 1 && lines[to - 1].isBlank()) to--
        repeat(to - from) { lines.removeAt(from) }
        while (from > 0 && from < lines.size && lines[from].isBlank() && lines[from - 1].isBlank()) lines.removeAt(from)
        file.writeText(lines.joinToString("\n", postfix = "\n").replace(Regex("\n{3,}$"), "\n"))
        return true
    }
}
