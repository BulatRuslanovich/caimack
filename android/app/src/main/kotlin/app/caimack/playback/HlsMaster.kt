// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import java.io.IOException
import java.net.HttpURLConnection.HTTP_ACCEPTED
import java.net.HttpURLConnection.HTTP_OK
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

internal const val HLS_STATUS = "X-Caimack-HLS-Status"

internal fun hlsRetryDelay(status: String?, attempts: Int): Long? =
    if (attempts <= 2 && (status == "preparing" || status == "busy")) 2_000L else null

internal suspend fun OkHttpClient.hlsMaster(url: HttpUrl): String? = withContext(Dispatchers.IO) {
    val request = Request.Builder().url(url).build()
    var attempts = 0
    try {
        while (true) {
            val wait = newCall(request).execute().use { response ->
                when (response.code) {
                    HTTP_OK -> return@withContext response.body.string()
                    HTTP_ACCEPTED -> hlsRetryDelay(response.header(HLS_STATUS), ++attempts)
                    else -> null
                }
            } ?: break
            delay(wait)
        }
    } catch (_: IOException) {
        // The original stream is still available when probing the master fails.
    }
    null
}
