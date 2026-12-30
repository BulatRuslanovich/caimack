// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.sync

import app.caimack.api.Track
import app.caimack.playback.LibraryAudio
import app.caimack.playback.RestartAudio
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class SyncPolicyTest {
    @Test fun noImplicitPermissionForCellularVpnOrRoaming() {
        val lan = SyncPolicy()
        val remote = SyncPolicy(remote = true)
        val actions = remote.copy(metered = TransferLevel.ACTIONS)
        val full = remote.copy(metered = TransferLevel.FULL)
        assertEquals(TransferLevel.FULL, lan.level(true, false, false, true, true))
        assertEquals(TransferLevel.BLOCKED, lan.level(true, false, true, true, true))
        assertEquals(TransferLevel.BLOCKED, lan.level(true, false, false, false, true))
        assertEquals(TransferLevel.BLOCKED, remote.level(false, true, false, true, true))
        assertEquals(TransferLevel.FULL, remote.level(true, false, true, true, true))
        assertEquals(TransferLevel.ACTIONS, actions.level(true, false, false, false, true))
        assertEquals(TransferLevel.ACTIONS, actions.level(false, false, true, true, true))
        assertEquals(TransferLevel.BLOCKED, full.level(false, true, true, true, false))
        assertEquals(TransferLevel.BLOCKED, full.level(false, false, true, true, false))
        assertEquals(TransferLevel.ACTIONS, actions.copy(roaming = true).level(false, true, false, false, false))
        assertEquals(TransferLevel.BLOCKED, remote.copy(roaming = true).level(false, true, false, false, false))
    }

    @Test fun limitsAllRequestsToTheConfiguredBasePath() {
        val base = "https://music.example:8443/a/".toHttpUrl()
        assertTrue(sameDestination(base, base.resolve("api/auth/refresh")!!))
        for (invalid in listOf(
            "http://music.example:8443/a/api/sync/status", "https://music.example/a/api/sync/status",
            "https://music.example.invalid:8443/a/api/sync/status", "https://user@music.example:8443/a/api/sync/status",
            "/other/api/sync/status", "api/../escape", "api/%2fescape",
        )) assertFalse(invalid, sameDestination(base, base.resolve(invalid)!!))
    }

    @Test fun rejectsAmbiguousDetailsAndDuplicateArtworkBeforeAcceptingAnExport() {
        val reader = SnapshotJson(Json)
        fun decode(source: String) = reader.read(source.byteInputStream())
        val valid = """{"lyrics":{"one":{"trackId":"one","plain":"hello"}},"waveforms":{}}"""
        assertEquals(Json.parseToJsonElement(valid), decode(valid))
        for (source in listOf(
            """{"lyrics":{"one":null}}""",
            """{"waveforms":null}""",
            """{"lyrics":{"one":{"trackId":"two"}}}""",
            """{"lyrics":{"one":{},"one":{}}}""",
            """{"waveforms":{"two":{"trackId":"one"}}}""",
            """{"waveforms":{"two":[]}}""",
            """{"waveforms":{},"waveforms":{}}""",
        )) assertTrue(source, runCatching { decode(source) }.isFailure)

        val art = buildJsonObject { put("path", "api/playlists/p/cover"); put("version", "v1") }
        val invalid = buildJsonObject { put("assets", JsonArray(listOf(art, art))) }
        assertThrows(IllegalArgumentException::class.java) { invalid.validateAssets() }
    }

    @Test fun rejectsTruncatedOrOverBudgetDecodedExports() {
        val data = ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { it.write(ByteArray(4096)) }
        }.toByteArray()
        assertThrows(IOException::class.java) {
            ExportInput(GZIPInputStream(data.inputStream()), 4095).readBytes()
        }
        assertEquals(4096, ExportInput(GZIPInputStream(data.inputStream()), 4096).readBytes().size)
        assertThrows(IOException::class.java) {
            ExportInput(GZIPInputStream(data.copyOf(data.size - 1).inputStream())).readBytes()
        }
    }

    @Test fun checksAudioRangeLengthAndVersionBeforePassingAnyBytesToMedia3() {
        val file = LibraryAudio(Track("a", "One", "b", "Two", durationSeconds = 1),
            "https://music.example/api/sync/tracks/a/audio?version=v1".toHttpUrl(), "v1", 10)
        fun check(code: Int = 206, range: String = "bytes 5-9/10", etag: String = "\"v1\"", bytes: Int = 5, resume: Boolean = true) {
            val request = Request.Builder().url(file.url).apply { if (resume) header("Range", "bytes=5-") }.build()
            val response = Response.Builder().code(code).request(request).protocol(Protocol.HTTP_1_1).message("")
                .header("Content-Range", range).header("ETag", etag).body(ByteArray(bytes).toResponseBody()).build()
            response.use { validateAudio(it, file) }
        }
        check()
        assertThrows(RestartAudio::class.java) { check(code = 200) }
        assertThrows(RestartAudio::class.java) { check(code = 416) }
        assertEquals(416, assertThrows(SyncHttpError::class.java) { check(code = 416, resume = false) }.code)
        assertThrows(IOException::class.java) { check(etag = "\"v2\"") }
        assertThrows(IOException::class.java) { check(range = "bytes 4-9/10") }
        assertThrows(IOException::class.java) { check(range = "bytes 5-9/11") }
        assertThrows(IOException::class.java) { check(bytes = 4) }
        assertEquals(412, assertThrows(SyncHttpError::class.java) { check(code = 412) }.code)
    }

    @Test fun honorsBothRetryAfterFormatsAndSpreadsConsecutiveRetries() {
        assertEquals(30_000L, retryAfterMillis("30"))
        assertEquals(60_000L, retryAfterMillis("Thu, 01 Jan 1970 00:01:00 GMT", now = 0))
        assertEquals(0L, retryAfterMillis("invalid"))
        assertTrue(retryDelay(2, 0) > retryDelay(1, 0))
        assertTrue(retryDelay(1, 600_000) >= 600_000)
    }

    @Test fun checksStatusOwnerAndVersionBeforeUpload() {
        val status = Json.parseToJsonElement("""{"serverId":"server","userId":"user","catalogRevision":"c1","stateRevision":"s1","statusVersion":1}""").jsonObject
        assertEquals(SyncVersions("server", "c1", "s1"), status.versions("user", null))
        assertThrows(BindingMismatch::class.java) { status.versions("other", null) }
        assertThrows(BindingMismatch::class.java) { status.versions("user", "other") }
        for (field in status.keys) {
            assertThrows(IllegalArgumentException::class.java) { JsonObject(status - field).versions("user", null) }
        }
        assertThrows(IllegalArgumentException::class.java) { status.with("statusVersion" to JsonPrimitive("1")).versions("user", null) }
    }
}
