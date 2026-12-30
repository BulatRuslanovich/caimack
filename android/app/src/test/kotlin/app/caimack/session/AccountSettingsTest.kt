// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.session

import app.caimack.api.UserSettings
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class AccountSettingsTest {
    @Test fun failedSaveKeepsTheConfirmedQuality() = runBlocking {
        val settings = AccountSettings { "phone" }
        settings.sync { UserSettings("Low") }
        val failure = runCatching { settings.sync { throw IOException() } }
        assertTrue(failure.isFailure)
        assertEquals("Low", settings.state.value.quality)
        assertEquals("""{"quality":"Normal"}""", Json.encodeToString(UserSettings("Normal")))
    }

    @Test fun aSlowCarReadCannotOverwriteANewerSelection() = runBlocking {
        val settings = AccountSettings { "phone" }
        val response = CompletableDeferred<UserSettings>()
        launch(start = CoroutineStart.UNDISPATCHED) { settings.sync { response.await() } }
        val save = launch(start = CoroutineStart.UNDISPATCHED) { settings.sync { UserSettings("Low") } }
        response.complete(UserSettings("Original"))
        save.join()
        assertEquals("Low", settings.state.value.quality)
    }

    @Test fun switchingAccountsDiscardsOldResponsesAndQueuedWrites() = runBlocking {
        var owner = "one"
        val settings = AccountSettings { owner }
        settings.sync { UserSettings("Original") }
        val response = CompletableDeferred<UserSettings>()
        launch(start = CoroutineStart.UNDISPATCHED) { settings.sync { response.await() } }
        val save = launch(start = CoroutineStart.UNDISPATCHED) {
            settings.sync { error("must not update the next account") }
        }
        owner = "two"
        settings.reset()
        response.complete(UserSettings("Low"))
        save.join()
        assertEquals("Normal", settings.state.value.quality)
    }
}
