// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.caimack.R

@Composable
private fun Caption(text: String) {
    Text(text, style = Type.small.copy(fontWeight = FontWeight.Bold), color = LocalRecapColors.current.accent)
}

@Composable
private fun Divider() {
    HorizontalDivider(color = LocalRecapColors.current.ink.copy(alpha = 0.28f))
}

@Composable
internal fun storyWindowHeight() = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }

@Composable
internal fun SummaryFacts(facts: List<Pair<String, String>>) {
    val colors = LocalRecapColors.current
    Column(Modifier.fillMaxWidth()) {
        facts.forEachIndexed { index, (label, value) ->
            Divider()
            Column(Modifier.padding(vertical = 8.dp)) {
                Caption(label)
                Text(value, style = if (index == 0) Type.title else Type.section, color = colors.ink)
            }
        }
        Divider()
    }
}

@Composable
internal fun listeningTime(seconds: Long): String {
    val hours = (seconds / 3600).toInt()
    val minutes = ((seconds % 3600) / 60).toInt()
    return when {
        hours == 0 -> stringResource(R.string.unit_minutes, minutes.coerceAtLeast(if (seconds > 0) 1 else 0))
        minutes == 0 -> stringResource(R.string.unit_hours, hours)
        else -> stringResource(R.string.unit_hours_minutes, hours, minutes)
    }
}
