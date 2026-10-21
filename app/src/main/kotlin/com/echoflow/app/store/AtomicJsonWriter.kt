package com.echoflow.app.store

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal class AtomicJsonWriter(
    private val replace: (File, File) -> Unit = { staged, target ->
        Files.move(staged.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    },
    private val writeBytes: (FileOutputStream, ByteArray) -> Unit = { stream, bytes -> stream.write(bytes) },
) {
    fun write(target: File, text: String) {
        val directory = target.parentFile ?: throw IOException("Missing storage directory")
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Storage directory unavailable")
        // A same-directory rename keeps readers on either the complete old or complete new file.
        // If atomic replacement is unsupported, fail rather than truncate the original.
        val staged = File.createTempFile(".echoflow-", ".tmp", directory)
        try {
            FileOutputStream(staged).use { stream ->
                writeBytes(stream, text.toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            replace(staged, target)
        } finally {
            staged.delete()
        }
    }
}
