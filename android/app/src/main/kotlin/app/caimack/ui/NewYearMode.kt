// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import java.time.LocalDate
import java.time.Month

internal enum class NewYearMode(val key: String) {
    Auto("auto"),
    On("on"),
    Off("off");

    fun isActive(date: LocalDate): Boolean = when (this) {
        Auto -> date.month == Month.DECEMBER || (date.month == Month.JANUARY && date.dayOfMonth <= 14)
        On -> true
        Off -> false
    }

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: Auto
    }
}

internal val LocalNewYearActive = staticCompositionLocalOf { false }

@Composable
internal fun rememberNewYearActive(mode: NewYearMode): Boolean {
    if (mode != NewYearMode.Auto) return mode == NewYearMode.On

    val context = LocalContext.current
    var active by remember { mutableStateOf(mode.isActive(LocalDate.now())) }
    LifecycleStartEffect(context) {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                active = mode.isActive(LocalDate.now())
            }
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        active = mode.isActive(LocalDate.now())
        onStopOrDispose { context.unregisterReceiver(receiver) }
    }
    return active
}
