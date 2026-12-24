package com.tealamore.nudge.assistant

import org.junit.Assert.assertEquals
import org.junit.Test

class AddressTest {

    private fun parse(text: String) = Address.parse(text) { it == "ts.net" || it.endsWith(".ts.net") }

    @Test
    fun `https is fine anywhere, and a missing slash is added`() {
        assertEquals("https://pc.tail1234.ts.net/", (parse(" https://pc.tail1234.ts.net ") as Address.Good).url.toString())
        assertEquals("https://example.com/nudge/", (parse("https://example.com/nudge") as Address.Good).url.toString())
    }

    @Test
    fun `plain http only inside the private link`() {
        assertEquals("http://pc.tail1234.ts.net:8420/", (parse("http://pc.tail1234.ts.net:8420") as Address.Good).url.toString())
        listOf("http://192.168.1.20:8420", "http://example.com", "http://ts.net.example.com", "http://evilts.net")
            .forEach { assertEquals(it, Address.NotPrivate, parse(it)) }
    }

    @Test
    fun `what isn't a plain address is turned away`() {
        listOf("", "my pc", "ftp://pc.ts.net", "https://user:secret@pc.ts.net", "https://pc.ts.net/?key=1", "https://pc.ts.net/#x")
            .forEach { assertEquals(it, Address.NotAnAddress, parse(it)) }
    }
}
