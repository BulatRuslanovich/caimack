// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.audiobooks

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

class AudiobookRecoveryDeviceTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun resumesCompletedChaptersAcrossRestartsAndRepairsOnlyTheMissingOne() = runBlocking {
        val account = AudiobookAccount("https://example.invalid/".toHttpUrl(), "alice")
        val book = Audiobook("book", "Book", durationMs = 10_000, chapters = (1..10).map {
            AudiobookChapter("c$it", "Chapter $it", 1000, 4, "/audio/$it")
        })
        val calls = CopyOnWriteArrayList<String>()
        val interrupt = AtomicBoolean(true)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            val audio = path.startsWith("/audio/")
            if (audio) calls.add(path)
            val success = audio && !(path == "/audio/9" && interrupt.getAndSet(false))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if (success) 200 else 503).message("fixture").body("data".toResponseBody()).build()
        }.build()
        val api = Retrofit.Builder().baseUrl(account.server).client(client)
            .addConverterFactory(Json.asConverterFactory("application/json".toMediaType()))
            .build().create(AudiobookApi::class.java)
        suspend fun restart(block: suspend AudiobookStore.() -> Unit) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val store = AudiobookStore(temp.root, Json, client, api, scope, { account }, flowOf(account), { true })
                withTimeout(10_000) {
                    store.state.first { it.ready }
                    store.block()
                }
            } finally { scope.coroutineContext.job.cancelAndJoin() }
        }
        restart {
            download(book)
            state.first { book.id in it.failedDownloads && it.downloading.isEmpty() }
            assertEquals((1..9).map { "/audio/$it" }, calls.toList())
        }
        calls.clear()
        restart {
            download(book)
            state.first { book.id in it.downloaded && it.downloading.isEmpty() }
            assertEquals(listOf("/audio/9", "/audio/10"), calls.toList())
            assertTrue(File(checkNotNull(audio(account, book, book.chapters[2]).path)).delete())
        }
        calls.clear()
        restart {
            assertFalse(book.id in state.value.downloaded)
            download(book)
            state.first { book.id in it.downloaded && it.downloading.isEmpty() }
            assertEquals(listOf("/audio/3"), calls.toList())
            assertEquals("file", audio(account, book, book.chapters[2]).scheme)
        }
    }
}
