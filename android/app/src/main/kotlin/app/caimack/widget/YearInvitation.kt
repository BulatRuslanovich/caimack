// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.widget.RemoteViews
import androidx.core.graphics.createBitmap
import app.caimack.MainActivity
import app.caimack.R
import app.caimack.YearEdition
import app.caimack.YearRecaps
import app.caimack.ui.Appearance
import app.caimack.ui.YearArt
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal fun yearInvitation(context: Context, manager: AppWidgetManager, ids: IntArray, edition: YearEdition): () -> Unit {
    val app = Appearance.localized(context)
    val intent = Intent(app, MainActivity::class.java).apply {
        action = YearRecaps.WIDGET_ACTION
        putExtra(YearRecaps.INVITATION, edition.invitation)
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
    }
    val open = PendingIntent.getActivity(app, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    val year = checkNotNull(edition.data.story).year
    val sizes = ids.toList().groupBy { id ->
        val options = manager.getAppWidgetOptions(id)
        val width = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 300).coerceIn(80, 980)
        val height = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 145).coerceIn(40, 800)
        width to height
    }
    val views = sizes.map { (size, targets) ->
        targets.toIntArray() to RemoteViews(app.packageName, R.layout.widget_year).apply {
            setImageViewBitmap(android.R.id.background, drawInvitation(app, year, size.first, size.second))
            setContentDescription(android.R.id.background, app.getString(R.string.year_intro, year))
            setOnClickPendingIntent(android.R.id.background, open)
        }
    }
    return { views.forEach { (targets, view) -> manager.updateAppWidget(targets, view) } }
}

internal fun drawInvitation(context: Context, year: Int, width: Int, height: Int): Bitmap {
    val scale = min(context.resources.displayMetrics.density, sqrt(410_000f / (width * height)))
    val bitmap = createBitmap((width * scale).roundToInt(), (height * scale).roundToInt())
    val w = width.toFloat()
    val h = height.toFloat()
    val radius = min(23f, .34f * h)
    val canvas = Canvas(bitmap).apply {
        scale(scale, scale)
        clipPath(Path().apply { addRoundRect(0f, 0f, w, h, radius, radius, Path.Direction.CW) })
        drawColor(YearArt.INK)
    }
    val art = YearArt()
    val type = YearArt.black(context)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = type; letterSpacing = -.035f }

    fun label(res: Int, y: Float, size: Float, left: Boolean = false, color: Int = YearArt.LILAC) {
        val text = context.getString(res, year)
        paint.color = color
        paint.textAlign = if (left) Paint.Align.LEFT else Paint.Align.CENTER
        paint.textSize = size
        paint.textSize *= min(1f, w * (if (left) .62f else .88f) / paint.measureText(text))
        canvas.drawText(text, if (left) 12f else w / 2, y + paint.textSize * .35f, paint)
    }

    when {
        h < 96f || w > 3.25f * h -> {
            art.rings(canvas, w * .90f, -.34f * h, .41f * w, -24f, .47f)
            label(R.string.year_invite, .66f * h, min(18f, .29f*h), left = true)
        }
        w < 1.36f * h && w < 235f -> {
            art.rings(canvas, .37f * w, -.22f * h, .68f * w, 15f, .67f)
            label(R.string.year_title, .45f*h, w * .14f)
            YearArt.chrome(canvas, type, year.toString(), w/2, .75f*h, w*.81f, .32f*h)
        }
        h < 195f || w > 1.82f * h -> {
            art.rings(canvas, .47f * w, -.36f * h, h*.98f, -6f, .69f)
            label(R.string.year_widget, h * .48f, min(17f, .13f * h))
            YearArt.chrome(canvas, type, year.toString(), w/2, h*.76f, w*.72f, .345f*h)
        }
        else -> {
            art.rings(canvas, .28f * w, -.29f * h, w*.55f, -15f, .63f)
            art.rings(canvas, .69f * w, 1.31f * h, w*.55f, -17f, .63f)
            label(R.string.year_invite, h * .385f, w * .092f)
            label(R.string.year_intro, h * .52f, w * .051f)
            val bounds = RectF(.24f*w, .61f*h, .76f*w, .79f*h)
            paint.color = Color.WHITE
            canvas.drawRoundRect(bounds, h, h, paint)
            label(R.string.year_start, .7f*h, w*.043f, color = YearArt.INK)
        }
    }

    val d = min(21f, h * .29f)
    val inset = min(11f, h * .15f)
    val side = d * 1.74f
    val edge = (inset + (d - side) / 2).roundToInt()
    paint.color = 0xc5121019.toInt()
    canvas.drawCircle(inset + d/2, inset + d/2, .62f * d, paint)
    context.getDrawable(R.drawable.ic_launcher_foreground)?.apply {
        setBounds(edge, edge, edge + side.roundToInt(), edge + side.roundToInt())
        draw(canvas)
    }
    val x = w - inset - d/2
    val y = inset + d/2
    paint.color = Color.WHITE
    canvas.drawCircle(x,y,d/2,paint)
    paint.color = YearArt.INK
    paint.strokeWidth = d * .077f
    paint.strokeCap = Paint.Cap.ROUND
    paint.style = Paint.Style.STROKE
    canvas.drawPath(Path().apply {
        moveTo(x-.16f*d,y+.16f*d)
        lineTo(x+.16f*d,y-.16f*d)
        lineTo(x+.16f*d,y+.12f*d)
        moveTo(x+.16f*d,y-.16f*d)
        lineTo(x-.12f*d,y-.16f*d)
    }, paint)
    return bitmap
}
