package jav.cap

import jav.link.LinkJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File

/** One thing that came in: new mail, a new chat message… [device] = the module's uuid, [source] = its capability. */
@Serializable
data class Notification(val id: Long, val device: String, val deviceName: String, val source: String, val title: String,
                        val text: String = "", val at: Long, val key: String = "")

/**
 * The notification bucket (owner: "notification buckets … part of the proxy"): devices push `notification` events over
 * their link (Jav-DCM `DcmEngine.notify`), the brains read them (`GET /client/notifications`) and clear what the owner
 * has heard. Kept in [file] (cap-notifications.json beside cap.conf, private) across restarts: the newest 500, none older
 * than 7 days; one per (device, key).
 */
class NotificationBucket(private val file: File?, private val clock: () -> Long = System::currentTimeMillis) {
    private val items = ArrayList<Notification>()
    private var nextId = 1L

    init {
        runCatching { file?.takeIf { it.exists() }?.readText()?.let { LinkJson.decodeFromString(ListSerializer(Notification.serializer()), it) } }
            .getOrNull()?.let { items += it; nextId = (it.maxOfOrNull { n -> n.id } ?: 0) + 1 }
    }

    /** A device's event data {source, title, text?, key?, at?}. Null = not taken (no title, or already there). */
    @Synchronized fun add(device: String, deviceName: String, data: JsonObject?): Notification? {
        fun s(k: String) = data?.get(k)?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val title = s("title").take(300).ifEmpty { return null }
        val key = s("key").take(300)
        if (key.isNotEmpty() && items.any { it.device == device && it.key == key }) return null
        val n = Notification(nextId++, device, deviceName, s("source").ifEmpty { "device" }.take(40), title, s("text").take(2_000),
            data?.get("at")?.jsonPrimitive?.longOrNull ?: clock(), key)
        items += n
        prune(); save()
        return n
    }

    /** After [since] (an id), oldest first; [source] = only that kind. */
    @Synchronized fun list(since: Long = 0, source: String? = null): List<Notification> {
        prune()
        return items.filter { it.id > since && (source == null || it.source == source) }
    }

    /** Clears ids up to [upTo] (all when null), or just [ids]; how many went. */
    @Synchronized fun clear(upTo: Long? = null, ids: Set<Long>? = null): Int {
        val before = items.size
        items.removeAll { n -> if (ids != null) n.id in ids else upTo == null || n.id <= upTo }
        if (items.size != before) save()
        return before - items.size
    }

    val last: Long @Synchronized get() = nextId - 1

    private fun prune() {
        val old = clock() - 7 * 86_400_000L
        items.removeAll { it.at < old }
        while (items.size > 500) items.removeAt(0)
    }

    private fun save() {
        val f = file ?: return
        runCatching {
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(LinkJson.encodeToString(ListSerializer(Notification.serializer()), items))
            java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
