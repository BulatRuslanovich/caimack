// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.session

import app.caimack.api.UserSettings
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class AccountSettings(private val account: () -> String?) {
    private val lock = Mutex()
    private val defaults = UserSettings("Normal")
    val state = MutableStateFlow(defaults)

    fun reset() {
        state.value = defaults
    }

    // Phone and car share one stream preference. Apply only confirmed responses in request order.
    suspend fun sync(request: suspend () -> UserSettings) {
        val owner = account() ?: return
        lock.withLock {
            if (owner != account()) return
            val confirmed = request()
            currentCoroutineContext().ensureActive()
            if (owner == account()) state.value = confirmed
        }
    }
}
