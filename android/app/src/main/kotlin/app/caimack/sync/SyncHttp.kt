// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.sync

import app.caimack.playback.LibraryAudio
import app.caimack.playback.RestartAudio
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.random.Random
import okhttp3.Response

internal class SyncHttpError(response: Response) : IOException("Sync HTTP ${response.code}") {
    val code = response.code
    val retryAfter = response.header("Retry-After")?.let(::retryAfterMillis) ?: 0L
}

internal fun retryAfterMillis(header: String, now: Long = System.currentTimeMillis()): Long {
    val seconds = header.toLongOrNull()
    if (seconds != null) return seconds.coerceIn(0, (Long.MAX_VALUE - now) / 1000) * 1000
    return runCatching {
        (ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - now).coerceAtLeast(0)
    }.getOrDefault(0)
}

internal fun retryDelay(attempt: Int, minimum: Long): Long {
    val base = 30_000L shl attempt.coerceIn(0, 7)
    return maxOf(minimum, base + Random.nextLong(base / 2))
}

internal fun validateAudio(response: Response, file: LibraryAudio, legacy: Boolean) {
    val range = response.request.header("Range")
    // The versioned endpoint rejected a cached offset. Retry once without the cached prefix.
    if (response.code == 416 && range != null) throw RestartAudio()
    if (!response.isSuccessful) throw SyncHttpError(response)
    val version = response.header("ETag")
    if ((!legacy || version != null) && version != "\"${file.version}\"") throw IOException("Different audio version")
    if (!response.header("Content-Encoding", "identity").equals("identity", true)) throw IOException("Encoded audio")
    val start = range?.substringAfter("bytes=")?.substringBefore('-')?.toLongOrNull() ?: 0L
    val end = minOf(file.size - 1, range?.substringAfter('-')?.toLongOrNull() ?: Long.MAX_VALUE)
    when (response.code) {
        206 -> if (range == null || start !in 0..end ||
            response.header("Content-Range") != "bytes $start-$end/${file.size}") throw IOException("Invalid audio range")
        200 -> if (start != 0L) throw RestartAudio()
        else -> throw IOException("Invalid audio status")
    }
    val expected = if (response.code == 206) end - start + 1 else file.size
    val length = response.body.contentLength()
    if (length >= 0 && length != expected) throw IOException("Wrong audio length")
}
