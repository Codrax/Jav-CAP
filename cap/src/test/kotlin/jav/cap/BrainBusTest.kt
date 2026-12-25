package jav.cap

import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BrainBusTest {
    @Test fun messagesReachTheOtherBrain() {
        val bus = BrainBus()
        bus.hello("pc", "Jav on codrut-desktop", "codrut-desktop")
        bus.hello("phone", "Jav on samsung SM-S911B", "samsung SM-S911B")
        var got: List<BrainMessage> = emptyList()
        val t = thread { got = bus.receive("phone", 5_000) }
        Thread.sleep(100)
        bus.send("pc", "phone", "Remind the owner to call Ana.", null)
        t.join(5_000)
        assertEquals(listOf("Remind the owner to call Ana."), got.map { it.text })
        assertEquals("Jav on codrut-desktop", got.single().fromName)
        assertTrue(bus.receive("phone", 50).isEmpty())
        assertFailsWith<NoSuchElementException> { bus.send("pc", "nobody", "hi", null) }
    }

    @Test fun theMostConfidentBrainAnswers() {
        val bus = BrainBus(windowMs = 300)
        bus.hello("pc", "Jav on PC", "pc"); bus.hello("phone", "Jav on phone", "phone")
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
        val bus = BrainBus(windowMs = 5_000)
        bus.hello("pc", "Jav on PC", "pc")
        val t0 = System.currentTimeMillis()
        assertTrue(bus.claim("pc", 0.5).lead)
        assertTrue(System.currentTimeMillis() - t0 < 1_000)
    }

    @Test fun separateWakesAreSeparateRounds() {
        val bus = BrainBus(windowMs = 150)
        bus.hello("pc", "PC", "pc"); bus.hello("phone", "Phone", "phone")
        assertTrue(bus.claim("pc", 0.2).lead)          // only the PC heard this one
        Thread.sleep(200)
        assertTrue(bus.claim("phone", 0.1).lead)       // a later wake, only on the phone
    }
}
