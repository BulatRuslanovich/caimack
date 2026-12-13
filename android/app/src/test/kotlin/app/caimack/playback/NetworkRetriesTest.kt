// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import app.caimack.api.withNetworkRetries
import java.io.IOException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkRetriesTest {
    @Test fun succeedsOnSecondAttemptAndCancellationStopsRetries() = runTest {
        var attempts = 0
        val result = withNetworkRetries { if (++attempts == 1) throw IOException() else "ok" }
        assertEquals("ok", result)
        assertEquals(2, attempts)
        val job = launch { withNetworkRetries { attempts++; throw IOException() } }
        yield()
        job.cancelAndJoin()
        assertEquals(3, attempts)
    }
}
