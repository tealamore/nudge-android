package com.tealamore.nudge.assistant

import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException

/** Encrypts with a key that can't leave the phone. */
interface Sealer {
    fun seal(plain: ByteArray): ByteArray
    fun open(sealed: ByteArray): ByteArray
}

/** Keeps the assistant's key as a sealed file, so a copy of the app's files doesn't hold it. */
class KeyVault(private val file: File, private val sealer: Sealer) {

    @Synchronized
    fun save(key: String?) {
        if (key == null) {
            file.delete()
        } else {
            file.parentFile?.mkdirs()
            file.writeBytes(sealer.seal(key.toByteArray()))
        }
    }

    /** Null when none is saved, or when the phone can no longer open it and it has to be typed again. */
    @Synchronized
    fun read(): String? {
        if (!file.exists()) return null
        return try {
            String(sealer.open(file.readBytes()))
        } catch (e: GeneralSecurityException) {
            null
        } catch (e: ProviderException) {
            // Android's own key store is broken or busy.
            null
        } catch (e: IOException) {
            null
        }
    }

    companion object {
        /** What can go in a request header: visible characters, with no spaces. */
        fun looksRight(key: String) = key.length in 1..512 && key.all { it in '!'..'~' }
    }
}
