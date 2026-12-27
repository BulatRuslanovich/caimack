// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withSave
import app.caimack.R
import kotlin.math.min

/** The same iridescent grooves on a hardware canvas in the story and a launcher bitmap. */
internal class YearArt {
    // The paths and their gradients never change. Rasterize them once, then
    // let the GPU rotate a single texture for the lifetime of the story.
    class Animated(edge: Int) {
        private val texture = createBitmap(edge, edge).also {
            YearArt().rings(Canvas(it), edge / 2f, edge / 2f, edge * .38f, 0f)
            it.prepareToDraw()
        }
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

        fun rings(canvas: Canvas, x: Float, y: Float, diameter: Float, angle: Float) = canvas.withSave {
            val scale = diameter / (texture.width * .38f)
            translate(x, y)
            rotate(angle)
            scale(scale, scale)
            drawBitmap(texture, -texture.width / 2f, -texture.height / 2f, paint)
        }
    }

    private val contour = Path().apply {
        moveTo(-148f, 12f)
        cubicTo(-170f, -100f, -50f, -97f, 8f, -144f)
        cubicTo(103f, -219f, 170f, -116f, 133f, -21f)
        cubicTo(103f, 54f, 136f, 120f, 40f, 142f)
        cubicTo(-39f, 160f, -129f, 110f, -148f, 12f)
        close()
    }
    private val spectrum = LinearGradient(
        -110f, -150f, 90f, 153f,
        intArrayOf(0xff8271ed.toInt(), LILAC, 0xfffff5ba.toInt(), 0xffffbb50.toInt(),
            0xffbbffbe.toInt(), 0xff485128.toInt(), 0xff9cfcde.toInt(), LILAC, 0xff6053ed.toInt()),
        null, Shader.TileMode.CLAMP,
    )
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    fun rings(canvas: Canvas, x: Float, y: Float, diameter: Float, angle: Float, squash: Float = 1f) = canvas.withSave {
        translate(x, y)
        rotate(angle)
        scale(diameter / 400f, diameter * squash / 400f)
        for (i in 0..5) {
            line.shader = spectrum
            line.color = -1
            line.strokeWidth = 19f
            drawPath(contour, line)
            line.shader = null
            line.color = 0x660d0426
            line.strokeWidth = 8f
            drawPath(contour, line)
            line.color = 0xaffffacc.toInt()
            line.strokeWidth = 2.5f
            drawPath(contour, line)
            rotate(3f)
            scale(1.23f, 1.23f)
        }
    }

    companion object {
        const val INK = 0xff121019.toInt()
        const val LILAC = 0xffb5aaff.toInt()
        fun black(context: Context): Typeface = Typeface.create(ResourcesCompat.getFont(context, R.font.onest_variable), 900, false)

        fun chrome(canvas: Canvas, font: Typeface, text: String, x: Float, y: Float, width: Float, height: Float) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = font
                textSize = 100f
                letterSpacing = -0.07f
                textAlign = Paint.Align.CENTER
                textSize *= min(width / measureText(text), height / 74f)
                textSkewX = -0.19f
            }
            val h = paint.textSize * .74f
            paint.shader = LinearGradient(
                x - h * .12f, y - h * .52f, x + h * .12f, y + h * .52f,
                intArrayOf(0xffffc45c.toInt(), 0xfffff9c9.toInt(), 0xffafffdb.toInt(),
                    0xff628f4c.toInt(), 0xff89dcfa.toInt(), 0xffa697ff.toInt()),
                null, Shader.TileMode.CLAMP,
            )
            canvas.drawText(text, x - .09f * h, y + .5f * h, paint)
        }
    }
}
