// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.api

import java.io.IOException
import kotlinx.coroutines.delay

suspend fun <T> withNetworkRetries(load: suspend () -> T): T {
    for (pause in NETWORK_RETRY_PAUSES) {
        try {
            return load()
        } catch (_: IOException) {
            delay(pause)
        }
    }
    return load()
}
private val NETWORK_RETRY_PAUSES = listOf(1_000L, 3_000L)
