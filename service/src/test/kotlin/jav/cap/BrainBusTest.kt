package jav.cap

import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BrainBusTest {
    @Test fun theMostConfidentBrainAnswers() {
        val bus = BrainBus(windowMs = 300, othersOnline = { 1 }, nameOf = { if (it == "phone") "Jav on phone" else "Jav on PC" })
        var pc: WakeVerdict? = null
        var phone: WakeVerdict? = null
        val a = thread { pc = bus.claim("pc", 0.81) }
        Thread.sleep(80)
        val b = thread { phone = bus.claim("phone", 0.97) }
        a.join(3_000); b.join(3_000)
        assertTrue(phone!!.lead)
        assertFalse(pc!!.lead)
        assertEquals("phone", pc!!.winner)
        assertEquals(2, pc!!.claims)
    }

    @Test fun aloneLeadsAtOnce() {
        val bus = BrainBus(windowMs = 5_000, othersOnline = { 0 })
        val t0 = System.currentTimeMillis()
        assertTrue(bus.claim("pc", 0.5).lead)
        assertTrue(System.currentTimeMillis() - t0 < 1_000)
    }

    @Test fun separateWakesAreSeparateRounds() {
        val bus = BrainBus(windowMs = 150, othersOnline = { 1 })
        assertTrue(bus.claim("pc", 0.2).lead)          // only the PC heard this one
        Thread.sleep(200)
        assertTrue(bus.claim("phone", 0.1).lead)       // a later wake, only on the phone
    }
}
