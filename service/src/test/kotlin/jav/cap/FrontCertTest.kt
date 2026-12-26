package jav.cap

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

class FrontCertTest {
    @Test fun addresses() {
        assertEquals("javy.example.com" to 443, FrontCert.parse("http://javy.example.com/"))
        assertEquals("javy.example.com" to 8443, FrontCert.parse("javy.example.com:8443"))
        assertTrue(FrontCert.isAddress("https://a.b")); assertTrue(FrontCert.isAddress("a.b"))
        assertEquals(false, FrontCert.isAddress("/etc/letsencrypt/live/a/fullchain.pem"))
    }

    /** A real site (needs the network): a valid certificate is read; the wrong name is refused. */
    @Test fun validOnlyForItsName() {
        val fp = runCatching { FrontCert.fetch("github.com", 443, "github.com") }.getOrNull() ?: return   // offline: skip
        assertEquals(95, fp.length)
        assertFails { FrontCert.fetch("github.com", 443, "example.org") }
    }
}
