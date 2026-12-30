// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withTranslation
import app.caimack.R
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun RecapPosterActions(
    title: String,
    year: Int,
    month: Int?,
    facts: List<Pair<String, String>>,
    period: String? = null,
    playButton: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var exporting by remember { mutableStateOf(false) }
    val fileName = if (month == null) "caimack-$year.png" else "caimack-%04d-%02d.png".format(Locale.ROOT, year, month)

    fun export(share: Boolean) {
        if (exporting) return
        exporting = true
        scope.launch {
            try {
                val intent = withContext(Dispatchers.IO) {
                    val bitmap = renderRecapPoster(context, title, year, facts, period)
                    try {
                        if (share) {
                            val root = File(context.cacheDir, "share/recap").apply { mkdirs() }
                            val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)
                            root.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.deleteRecursively() }
                            val folder = Files.createTempDirectory(root.toPath(), "poster-").toFile()
                            cardShareIntent(context, bitmap, title, File(folder, fileName))
                        } else {
                            check(saveNamedCard(context, bitmap, fileName))
                            null
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }
                if (intent != null) context.startActivity(intent)
                else Toast.makeText(context, R.string.share_saved, Toast.LENGTH_SHORT).show()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                Toast.makeText(context, R.string.share_failed, Toast.LENGTH_SHORT).show()
            } finally {
                exporting = false
            }
        }
    }

    FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        playButton()
        RecapAction(stringResource(R.string.recap_save_png), Lucide.Download, primary = false, enabled = !exporting) { export(false) }
        RecapIconButton(Lucide.Share2, stringResource(R.string.share_share), outline = true, enabled = !exporting) { export(true) }
    }
}

internal fun renderRecapPoster(context: Context, title: String, year: Int, facts: List<Pair<String, String>>, period: String? = null): Bitmap {
    val width = ShareFormat.Story.width
    val height = ShareFormat.Story.height
    val bitmap = createBitmap(width, height)
    val canvas = Canvas(bitmap)
    val colors = if (period == null) RecapScene.Summary.colors else RecapScene.Year.colors
    val ink = colors.ink.toArgb()
    canvas.drawColor(colors.paper.toArgb())
    val groove = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colors.ink.copy(alpha = 0.18f).toArgb()
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    for (radius in 150..660 step 18) canvas.drawCircle(width.toFloat(), height + 40f, radius.toFloat(), groove)

    val inset = 84
    val textWidth = width - 2 * inset
    val display = ResourcesCompat.getFont(context, R.font.unbounded_medium) ?: Typeface.DEFAULT_BOLD
    val sans = ResourcesCompat.getFont(context, R.font.onest_variable) ?: Typeface.DEFAULT
    val bold = Typeface.create(sans, 650, false)
    val line = Paint().apply { color = ink; strokeWidth = 2f }
    val header = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; typeface = bold; textSize = 38f }
    canvas.drawText("Caimack", inset.toFloat(), 130f, header)
    canvas.drawText(year.toString(), width - inset - header.measureText(year.toString()), 130f, header)

    fun text(value: String, y: Float, size: Float, font: Typeface, lines: Int): Float {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (period != null && font == display) YearArt.LILAC else ink
            typeface = font
            textSize = size
        }
        val layout = StaticLayout.Builder.obtain(value, 0, value.length, paint, textWidth)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).setMaxLines(lines)
            .setEllipsize(TextUtils.TruncateAt.END).build()
        canvas.withTranslation(inset.toFloat(), y) { layout.draw(this) }
        return layout.height.toFloat()
    }

    if (period != null) {
        YearArt().rings(canvas, width * .38f, height + 675f, width * 1.51f, -6f, .52f)
        header.color = YearArt.LILAC
        header.textSize = 46f
        canvas.drawText(period, inset.toFloat(), height - 275f, header)
    }
    var y = 250f + text(title, 250f, 90f, display, 3) + 60f
    facts.forEach { (label, value) ->
        canvas.drawLine(inset.toFloat(), y, (width - inset).toFloat(), y, line)
        val labelHeight = text(label, y + 22f, 34f, sans, 1)
        val valueY = y + 29f + labelHeight
        y = valueY + text(value, valueY, 62f, bold, 2) + 35f
    }
    return bitmap
}
