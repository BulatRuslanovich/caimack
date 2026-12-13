// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.storage

import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class LocalFilesTest {
    @Test fun previousAccountKeysAndBinaryHashesRemainReadable() {
        assertEquals("379312107f10595c60d0d9db519da4dae4af5ec63a74bbd89ba6323af4ccf698",
            sha256("https://example.test/\nowner"))
        assertEquals("89273d2f70b93285bb7ddb4bcee86a5347ca7159352e3cbdd20c23e9d1e507d3",
            sha256(byteArrayOf(0, 127, -128, -1)))
    }

    @Test fun overlappingWritersCannotPublishEachOthersPartialData() {
        val folder = Files.createTempDirectory("caimack-write").toFile()
        val target = folder.resolve("queue.json")
        try {
            target.writeText("previous")
            assertThrows(IOException::class.java) {
                replaceFile(target) { first ->
                    first.write("unfinished".encodeToByteArray())
                    assertEquals("previous", target.readText())
                    replaceFile(target) { second -> second.write("complete".encodeToByteArray()) }
                    first.write(42)
                    throw IOException("cancelled")
                }
            }
            assertEquals("complete", target.readText())
            assertEquals(listOf(target), folder.listFiles()!!.toList())
        } finally { folder.deleteRecursively() }
    }
}
