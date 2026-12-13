// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import app.caimack.api.Paged
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class BrowserPageTest {
    @Test fun hostPagesCrossActualServerBoundaries() = runTest {
        val catalog = (0..401).toList()
        for (size in listOf(199, 200, 201)) for (page in 0..3) {
            val actual = browserPage(page, size) { number ->
                Paged(catalog.drop((number - 1) * 80).take(80), catalog.size, number, 80)
            }
            assertEquals(catalog.drop(page * size).take(size), actual)
        }
    }
}
