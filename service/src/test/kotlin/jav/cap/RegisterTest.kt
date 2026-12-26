package jav.cap

import kotlin.test.Test
import kotlin.test.assertEquals

class RegisterTest {
    @Test fun addsUpdatesAndKnows() {
        val f = kotlin.io.path.createTempFile("cap", ".conf").toFile()
        f.writeText("[cap]\nid=x\npassword_hash=x\n# my phone\n[11111111-2222-4333-8444-555555555555]\nname=old\nhost=10.0.0.2\nkey=k1\n")
        assertEquals("added", CapRegister.register(f, "66666666-7777-4888-9999-aaaaaaaaaaaa", "Jav on pc", "k2"))
        assertEquals("known", CapRegister.register(f, "66666666-7777-4888-9999-aaaaaaaaaaaa", "Jav on pc", "k2"))
        assertEquals("updated", CapRegister.register(f, "11111111-2222-4333-8444-555555555555", "phone", "k3"))
        val c = CapConfigFile.load(f).first
        assertEquals("k3", c.devices["11111111-2222-4333-8444-555555555555"]!!.key); assertEquals("10.0.0.2", c.devices["11111111-2222-4333-8444-555555555555"]!!.host)
        assertEquals("Jav on pc", c.devices["66666666-7777-4888-9999-aaaaaaaaaaaa"]!!.name)
        assert("# my phone" in f.readText())
        assertEquals(true, CapRegister.unregister(f, "66666666-7777-4888-9999-AAAAAAAAAAAA"))
        assertEquals(false, CapRegister.unregister(f, "66666666-7777-4888-9999-aaaaaaaaaaaa"))
        val after = CapConfigFile.load(f).first
        assertEquals(setOf("11111111-2222-4333-8444-555555555555"), after.devices.keys)
        assert("registered by a client" !in f.readText()) { f.readText() }
        assert("# my phone" in f.readText())
    }
}
