// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HlsMasterTest {
    @Test fun onlyTransientResponsesAllowTwoRetries() {
        for (reason in listOf("busy", "preparing")) {
            assertEquals(2_000L, hlsRetryDelay(reason, 1))
            assertEquals(2_000L, hlsRetryDelay(reason, 2))
            assertNull(hlsRetryDelay(reason, 3))
        }
        for (reason in listOf("original", null, "unknown")) assertNull(hlsRetryDelay(reason, 1))
    }

    @Test fun probeClosesPendingResponsesAndStopsAtOriginal() = runBlocking {
        MockWebServer().use { web ->
            web.start()
            web.enqueue(MockResponse.Builder().code(202).addHeader(HLS_STATUS, "original").build())
            web.enqueue(MockResponse.Builder().code(202).addHeader(HLS_STATUS, "preparing").build())
            web.enqueue(MockResponse.Builder().body("#EXTM3U").build())
            val client = OkHttpClient()
            val url = web.url("/hls/master.m3u8")
            assertNull(client.hlsMaster(url))
            assertEquals(1, web.requestCount)
            assertEquals("#EXTM3U", client.hlsMaster(url))
            assertEquals(3, web.requestCount)
        }
    }
}
