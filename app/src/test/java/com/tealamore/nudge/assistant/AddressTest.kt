package com.tealamore.nudge.assistant

import org.junit.Assert.assertEquals
import org.junit.Test

class AddressTest {

    /** As in the debug build, where only the emulator's own computer may use plain http. */
    private fun parse(text: String) = Address.parse(text) { it == "10.0.2.2" }

    @Test
    fun `https is fine, and a missing slash is added`() {
        assertEquals("https://pc.tail1234.ts.net/", (parse(" https://pc.tail1234.ts.net ") as Address.Good).url.toString())
        assertEquals("https://example.com/nudge/", (parse("https://example.com/nudge") as Address.Good).url.toString())
    }

    @Test
    fun `plain http is turned away, a Tailscale name included`() {
        listOf("http://pc.tail1234.ts.net:8420", "http://192.168.1.20:8420", "http://example.com", "http://10.0.2.2.example.com")
            .forEach { assertEquals(it, Address.NotPrivate, parse(it)) }
        assertEquals("http://10.0.2.2:8420/", (parse("http://10.0.2.2:8420") as Address.Good).url.toString())
    }

    @Test
    fun `what isn't a plain address is turned away`() {
        listOf("", "my pc", "ftp://pc.ts.net", "https://user:secret@pc.ts.net", "https://pc.ts.net/?key=1", "https://pc.ts.net/#x")
            .forEach { assertEquals(it, Address.NotAnAddress, parse(it)) }
    }
}
