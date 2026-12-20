package com.waarchive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerUrlTest {

    @Test
    fun normalizeAddsHttpsAndStripsTrailingSlashOrLogin() {
        assertEquals("https://wa.example.com", ServerUrl.normalize("wa.example.com"))
        assertEquals("https://wa.example.com", ServerUrl.normalize("  https://wa.example.com/  "))
        assertEquals("https://wa.example.com", ServerUrl.normalize("https://wa.example.com/login"))
        assertEquals("https://wa.example.com", ServerUrl.normalize("https://wa.example.com/index.html"))
        assertEquals("http://192.168.1.50:8777", ServerUrl.normalize("http://192.168.1.50:8777/"))
        assertEquals("https://wa.example.com", ServerUrl.normalize("https://wa.example.com:443/"))
        assertEquals("http://wa.example.com", ServerUrl.normalize("http://wa.example.com:80/"))
    }

    @Test
    fun normalizeRejectsInvalidOrUnsafeInputs() {
        assertNull(ServerUrl.normalize(""))
        assertNull(ServerUrl.normalize("   "))
        assertNull(ServerUrl.normalize("javascript:alert(1)"))
        assertNull(ServerUrl.normalize("file:///etc/passwd"))
        assertNull(ServerUrl.normalize("https://bad host/"))
        assertNull(ServerUrl.normalize("https://"))
    }

    @Test
    fun sameOriginMatchesSchemeHostAndEffectivePort() {
        assertTrue(ServerUrl.sameOrigin("https://wa.example.com/login", "https://wa.example.com"))
        assertTrue(ServerUrl.sameOrigin("https://wa.example.com:443/", "https://wa.example.com"))
        assertTrue(ServerUrl.sameOrigin("http://192.168.1.5:8777/api/lock", "http://192.168.1.5:8777"))
        assertFalse(ServerUrl.sameOrigin("http://wa.example.com/", "https://wa.example.com"))
        assertFalse(ServerUrl.sameOrigin("https://other.example.com/", "https://wa.example.com"))
        assertFalse(ServerUrl.sameOrigin("http://192.168.1.5:8778/", "http://192.168.1.5:8777"))
    }

    @Test
    fun hostLabelFormatsHostAndOptionalPort() {
        assertEquals("wa.example.com", ServerUrl.hostLabel("https://wa.example.com"))
        assertEquals("192.168.1.5:8777", ServerUrl.hostLabel("http://192.168.1.5:8777"))
    }
}
