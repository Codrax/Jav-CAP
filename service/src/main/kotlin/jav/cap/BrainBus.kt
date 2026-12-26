package jav.cap

import kotlinx.serialization.Serializable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Who answers a wake word several brains heard: [lead] for one of them, quiet for the others. */
@Serializable
data class WakeVerdict(val lead: Boolean, val winner: String, val winnerName: String, val claims: Int)

/**
 * The wake referee. Brains are devices of the proxy (cap.conf entries, capability "ai"); [othersOnline] counts the
 * linked ones other than a claimer. Every brain that hears the wake word claims it with its heat (wake score + how recently the owner talked to it, computed by the brain); claims within
 * [windowMs] of the first are one round, the highest heat leads (ties: the earliest), the others stay quiet.
 * A brain alone leads at once.
 */
class BrainBus(
    private val clock: () -> Long = System::currentTimeMillis,
    private val windowMs: Long = 400,
    /** Brains linked right now, other than this uuid. */
    private val othersOnline: (String) -> Int = { 0 },
    /** A brain's display name. */
    private val nameOf: (String) -> String = { it },
) {
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "wake-referee").apply { isDaemon = true } }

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
        val others = othersOnline(id)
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
        return WakeVerdict(winner.id == id, winner.id, nameOf(winner.id), synchronized(this) { r.claims.size })
    }

    private fun decide(r: Round) {
        val w = synchronized(this) { r.claims.sortedWith(compareByDescending<Claim> { it.score }.thenBy { it.at }).first() }
        r.decided.complete(w)
    }
}
