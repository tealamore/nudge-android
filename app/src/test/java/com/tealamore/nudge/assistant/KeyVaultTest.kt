package com.tealamore.nudge.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.ProviderException

class KeyVaultTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val file by lazy { File(folder.root, "assistant.key") }

    @Test
    fun `the file on disk doesn't hold the key`() {
        val vault = KeyVault(file, TestSealer())
        vault.save("a-long-secret")
        assertEquals("a-long-secret", vault.read())
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains("a-long-secret"))
    }

    @Test
    fun `a key this phone can't open counts as none`() {
        KeyVault(file, TestSealer()).save("secret")
        assertNull(KeyVault(file, TestSealer()).read())
        file.writeBytes(ByteArray(3))
        assertNull(KeyVault(file, TestSealer()).read())
    }

    @Test
    fun `a broken key store counts as no key, and the app stays up`() {
        KeyVault(file, TestSealer()).save("secret")
        listOf(ProviderException(), IllegalStateException()).forEach { problem ->
            val broken = object : Sealer {
                override fun seal(plain: ByteArray) = throw problem
                override fun open(sealed: ByteArray) = throw problem
            }
            assertNull(KeyVault(file, broken).read())
        }
    }

    @Test
    fun `forgetting it deletes the file`() {
        val vault = KeyVault(file, TestSealer())
        vault.save("secret")
        vault.save(null)
        assertFalse(file.exists())
        assertNull(vault.read())
    }

    @Test
    fun `only what fits in a header is a key`() {
        assertTrue(KeyVault.looksRight("abc-DEF_123.~"))
        listOf("", "two words", "line\nbreak", "ключ", "x".repeat(513)).forEach { assertFalse(it, KeyVault.looksRight(it)) }
    }
}
