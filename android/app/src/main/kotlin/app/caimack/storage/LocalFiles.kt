// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.storage

import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
internal fun sha256(value: String): String = sha256(value.encodeToByteArray())

internal fun File.publishAs(target: File) {
    Files.move(toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}

/** The temporary file stays on the target filesystem, with a unique name per writer. */
internal fun replaceFile(target: File, durable: Boolean = true, write: (OutputStream) -> Unit) {
    val part = File.createTempFile("write-", ".part", target.absoluteFile.parentFile)
    try {
        part.outputStream().use { output ->
            write(output)
            if (durable) output.fd.sync()
        }
        part.publishAs(target)
    } finally {
        part.delete()
    }
}
