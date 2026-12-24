package com.tealamore.nudge.data

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * One value saved as a JSON file. The new version is written beside the old one and then swapped
 * in, so a crash or a dead battery leaves one of the two whole.
 */
class JsonFile<T>(
    private val file: File,
    private val serializer: KSerializer<T>,
    private val default: () -> T
) {
    private var cached: T? = null

    @Synchronized
    fun read(): T = cached ?: load().also { cached = it }

    @Synchronized
    fun write(value: T) {
        if (value == cached) return
        file.parentFile?.mkdirs()
        val next = File(file.path + ".new")
        FileOutputStream(next).use {
            it.write(json.encodeToString(serializer, value).toByteArray())
            // On the disk before the swap, or a dead battery could leave an empty file in its place.
            it.fd.sync()
        }
        Files.move(next.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        cached = value
    }

    @Synchronized
    fun update(change: (T) -> T): T = change(read()).also(::write)

    private fun load(): T {
        if (!file.exists()) return default()
        return try {
            json.decodeFromString(serializer, file.readText())
        } catch (e: IllegalArgumentException) {
            // Damaged or from an incompatible version. Keep it for a look, and start fresh.
            setAside()
            default()
        }
    }

    private fun setAside() {
        try {
            Files.move(file.toPath(), File(file.path + ".bad").toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            file.delete()
        }
    }

    private companion object {
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}
