package jav.cap

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** A brain (Jav instance) logged in to the proxy as a client. */
@Serializable
data class BrainPeer(val id: String, val name: String, val device: String, val since: Long, val lastSeen: Long)

@Serializable
data class BrainMessage(val id: Long, val from: String, val fromName: String, val to: String, val text: String,
                        val data: JsonObject? = null, val sentAt: Long)

/** Who answers a wake word several brains heard: [lead] for one of them, quiet for the others. */
@Serializable
data class WakeVerdict(val lead: Boolean, val winner: String, val winnerName: String, val claims: Int)

/**
 * Brains talking through the proxy. Presence: a brain says hello every few seconds (online while seen in the last
 * [onlineMs]). Messages: one inbox per brain, read with a long poll. Wake referee: every brain that hears the wake
 * word claims it with its wake score; claims within [windowMs] of the first are one round, the highest score leads
 * (ties: the earliest), the others stay quiet. A brain alone online leads at once.
 */
class BrainBus(
    private val clock: () -> Long = System::currentTimeMillis,
    private val onlineMs: Long = 30_000,
    private val windowMs: Long = 400,
) {
    private val peers = ConcurrentHashMap<String, BrainPeer>()
    private val inboxes = ConcurrentHashMap<String, LinkedBlockingQueue<BrainMessage>>()
    private val ids = AtomicLong()
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "wake-referee").apply { isDaemon = true } }

    fun hello(id: String, name: String, device: String): BrainPeer {
        val now = clock()
        val p = peers.compute(id) { _, old -> BrainPeer(id, name, device, old?.since ?: now, now) }!!
        inboxes.computeIfAbsent(id) { LinkedBlockingQueue(200) }
        return p
    }

    fun online(): List<BrainPeer> = peers.values.filter { clock() - it.lastSeen < onlineMs }.sortedBy { it.name }

    fun send(from: String, to: String, text: String, data: JsonObject?): BrainMessage {
        require(text.isNotBlank()) { "empty message" }
        val target = peers[to]?.takeIf { clock() - it.lastSeen < onlineMs } ?: throw NoSuchElementException("brain $to is not online")
        val m = BrainMessage(ids.incrementAndGet(), from, peers[from]?.name ?: from, target.id, text.take(2_000), data, clock())
        val q = inboxes.getValue(target.id)
        while (!q.offer(m)) q.poll()   // full: drop the oldest
        return m
    }

    /** Waits up to [waitMs] for messages, then returns everything waiting (maybe nothing). */
    fun receive(id: String, waitMs: Long): List<BrainMessage> {
        val q = inboxes.computeIfAbsent(id) { LinkedBlockingQueue(200) }
        val first = q.poll(waitMs.coerceIn(0, 30_000), TimeUnit.MILLISECONDS) ?: return emptyList()
        return listOf(first) + generateSequence { q.poll() }.toList()
    }

    // ---- wake referee

    private class Claim(val id: String, val score: Double, val at: Long)
    private class Round(val opened: Long) {
        val claims = ArrayList<Claim>()
        val decided = CompletableFuture<Claim>()
    }
    private var round: Round? = null

    /** Blocks until this claim's round is decided (about [windowMs]). */
    fun claim(id: String, score: Double): WakeVerdict {
        val now = clock()
        val others = online().count { it.id != id }
        val r: Round
        synchronized(this) {
            val open = round?.takeIf { !it.decided.isDone && now - it.opened < windowMs }
            r = open ?: Round(now).also { nr ->
                round = nr
                // Alone: no one to wait for.
                if (others == 0) { nr.claims += Claim(id, score, now); nr.decided.complete(nr.claims.first()) }
                else timer.schedule({ decide(nr) }, windowMs, TimeUnit.MILLISECONDS)
            }
            if (r.claims.none { it.id == id }) r.claims += Claim(id, score, now)
        }
        val winner = r.decided.get(windowMs + 2_000, TimeUnit.MILLISECONDS)
        return WakeVerdict(winner.id == id, winner.id, peers[winner.id]?.name ?: winner.id, synchronized(this) { r.claims.size })
    }

    private fun decide(r: Round) {
        val w = synchronized(this) { r.claims.sortedWith(compareByDescending<Claim> { it.score }.thenBy { it.at }).first() }
        r.decided.complete(w)
    }
}
