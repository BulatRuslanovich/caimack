// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import app.caimack.storage.replaceFile
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class QueueWriterTest {
    @Test fun failedCheckpointKeepsOldFileUntilLatestRetry() = runTest {
        val file = Files.createTempFile("queue", ".json").toFile()
        try {
            file.writeText("old")
            val writer = QueueWriter<String>(backgroundScope) { value ->
                if (value == "open") throw IOException()
                replaceFile(file) {
                    it.write(value.encodeToByteArray())
                    if (value == "partial") throw IOException()
                }
            }
            for (failure in listOf("open", "partial")) {
                writer.submit(failure)
                yield()
                assertNotNull(writer.failure.value)
                assertEquals("old", file.readText())
            }
            writer.submit("new")
            yield()
            assertNull(writer.failure.value)
            assertEquals("new", file.readText())
        } finally { file.delete() }
    }
}
