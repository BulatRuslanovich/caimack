// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.sync

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class VectorRequestTest {
    @Test fun onlyAcceptsACompleteDownloadWithTheRequestedVersion() {
        MockWebServer().use { server ->
            server.start()
            val vectors = VectorRequest(server.url("/api/sync/vectors"), "v1")
            val client = OkHttpClient()
            fun accepted(code: Int, etag: String?): Boolean {
                val response = MockResponse.Builder().code(code)
                if (etag != null) response.addHeader("ETag", etag)
                server.enqueue(response.build())
                return client.newCall(vectors.request).execute().use { vectors.matches(it) }
            }
            assertTrue(accepted(200, "\"v1\""))
            val sent = server.takeRequest()
            assertEquals("v1", sent.url.queryParameter("version"))
            assertEquals("identity", sent.headers["Accept-Encoding"])
            assertFalse(accepted(412, "\"v2\""))
            assertFalse(accepted(206, "\"v1\""))
            assertFalse(accepted(200, "\"v2\""))
            assertFalse(accepted(200, null))
        }
    }
}
