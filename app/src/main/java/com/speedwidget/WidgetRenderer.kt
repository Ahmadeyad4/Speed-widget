package com.speedwidget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import java.util.Locale
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Draws the whole widget as one Bitmap at the widget's actual pixel
 * size. That is what lets it shrink and grow cleanly: the number,
 * gauge and details are re-laid-out for the real size on every
 * resize instead of a fixed layout being stretched or clipped.
 *
 * Small sizes show only the number and unit; medium and large add
 * the enabled details (trip stats, compass, GPS accuracy).
 */
object WidgetRenderer {

    private val BG = Color.rgb(16, 20, 24)
    private val UNIT_DARK_BG = Color.rgb(159, 179, 200)
    private val DETAIL_DARK_BG = Color.rgb(199, 211, 223)
    private val GREEN = Color.rgb(53, 208, 127)
    private val AMBER = Color.rgb(245, 166, 35)
    private val RED = Color.rgb(229, 72, 77)

    fun render(
        context: Context,
        widthPx: Int,
        heightPx: Int,
        styleOverride: Int? = null,
        showGear: Boolean = true
    ): Bitmap {
        val density = context.resources.displayMetrics.density
        // Cap the bitmap so a huge widget cannot blow the RemoteViews
        // bitmap budget (a 4x4 widget at phone density would be
        // ~1260x1260 ARGB, several MB through the launcher); the
        // ImageView stretches it back and it stays crisp enough.
        var w = widthPx.coerceAtLeast(80)
        var h = heightPx.coerceAtLeast(60)
        val maxPixels = 1_000_000f
        val pixels = w.toFloat() * h.toFloat()
        if (pixels > maxPixels) {
            val scale = kotlin.math.sqrt(maxPixels / pixels)
            w = (w * scale).toInt().coerceAtLeast(80)
            h = (h * scale).toInt().coerceAtLeast(60)
        }
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val style = styleOverride ?: Prefs.style(context)
        val widthDp = w / density
        val heightDp = h / density
        val small = heightDp < 78f || widthDp < 145f
        val transparent = style == Prefs.STYLE_TRANSPARENT
        val lightText = Prefs.transparentLightText(context)

        val numberColor = when {
            SpeedState.overLimit && SpeedState.gpsActive -> RED
            transparent && !lightText -> BG
            else -> Color.WHITE
        }
        val unitColor = when {
            transparent && lightText -> Color.rgb(220, 230, 240)
            transparent -> Color.rgb(70, 82, 95)
            else -> UNIT_DARK_BG
        }
        val detailColor = when {
            transparent && lightText -> Color.rgb(235, 242, 248)
            transparent -> Color.rgb(45, 56, 68)
            else -> DETAIL_DARK_BG
        }

        if (!transparent) {
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = BG }
            val radius = 22f * density
            canvas.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), radius, radius, bgPaint)
        }

        val status = statusLine()
        val details = if (small) emptyList() else detailLines(context, status)
        val detailTextSize = (min(widthDp, heightDp) * 0.085f).coerceIn(11f, 17f) * density
        val detailsHeight = if (details.isEmpty()) 0f
            else details.size * detailTextSize * 1.45f + 6f * density
        val mainHeight = h - detailsHeight

        val numberText = if (SpeedState.running) {
            SpeedState.speedKmh.roundToInt().toString()
        } else {
            "--"
        }

        // A gauge arc in a short strip would shrink the number to
        // unreadable, so very small sizes fall back to the big
        // number; the arc returns as soon as there is height for it.
        if (style == Prefs.STYLE_GAUGE && heightDp >= 78f) {
            drawGauge(
                canvas, w, mainHeight, density, numberText,
                numberColor, unitColor, transparent, lightText
            )
        } else {
            drawNumber(
                canvas, w, h, mainHeight, density, small, details.isNotEmpty(),
                numberText, numberColor, unitColor, transparent
            )
        }

        // Details block along the bottom (medium/large sizes only).
        if (details.isNotEmpty()) {
            val paint = textPaint(detailTextSize, detailColor, bold = false)
            if (transparent) paint.setShadowLayer(5f, 0f, 2f, shadowFor(lightText))
            var y = mainHeight + detailTextSize * 1.25f
            for (line in details) {
                canvas.drawText(line, w / 2f, y, paint)
                y += detailTextSize * 1.45f
            }
        }

        if (showGear) drawGear(canvas, w, density, transparent, lightText)
        drawStatusDot(canvas, h, density)
        return bitmap
    }

    private fun statusLine(): String? = when {
        !SpeedState.running -> "اضغط للتشغيل"
        SpeedState.gpsProviderOff -> "GPS مطفي من إعدادات الهاتف"
        SpeedState.sleeping -> "يتحسس الحركة…"
        else -> null
    }

    private fun detailLines(context: Context, status: String?): List<String> {
        val lines = mutableListOf<String>()
        if (status != null) lines.add(status)
        if (Prefs.tripStatsOn(context)) {
            val max = SpeedState.maxKmh.roundToInt()
            val avg = SpeedState.averageKmh.roundToInt()
            lines.add("الأعلى $max  •  الرحلة ${formatDistance(SpeedState.distanceM)}  •  المتوسط $avg")
        }
        val smallParts = mutableListOf<String>()
        if (Prefs.compassOn(context) && SpeedState.bearingDeg >= 0f) {
            smallParts.add(compassName(SpeedState.bearingDeg))
        }
        if (Prefs.gpsAccuracyOn(context) && SpeedState.accuracyM >= 0f && SpeedState.gpsActive) {
            smallParts.add("دقة GPS ±${SpeedState.accuracyM.roundToInt()} م")
        }
        if (smallParts.isNotEmpty()) lines.add(smallParts.joinToString("  •  "))
        return lines
    }

    private fun formatDistance(meters: Float): String =
        if (meters < 1000f) "${meters.roundToInt()} م"
        else String.format(Locale.US, "%.1f كم", meters / 1000f)

    fun compassName(deg: Float): String {
        val names = arrayOf(
            "شمال", "شمال شرقي", "شرق", "جنوب شرقي",
            "جنوب", "جنوب غربي", "غرب", "شمال غربي"
        )
        val index = (((deg % 360f) + 360f) % 360f / 45f).roundToInt() % 8
        return names[index]
    }

    private fun drawNumber(
        canvas: Canvas,
        w: Int,
        h: Int,
        mainHeight: Float,
        density: Float,
        small: Boolean,
        hasDetails: Boolean,
        numberText: String,
        numberColor: Int,
        unitColor: Int,
        transparent: Boolean
    ) {
        val wide = w > h * 1.7f && !small
        val centerX = if (wide && hasDetails) w * 0.64f else w / 2f
        val maxNumberWidth = if (wide && hasDetails) w * 0.52f else w * 0.78f
        var fontSize = min(mainHeight * 0.72f, w * 0.46f)
        val numberPaint = textPaint(fontSize, numberColor, bold = true)
        fontSize = fitTextSize(numberPaint, numberText, maxNumberWidth, fontSize)
        numberPaint.textSize = fontSize
        if (transparent) {
            numberPaint.setShadowLayer(7f, 0f, 3f, Color.argb(160, 0, 0, 0))
        }
        val unitSize = (fontSize * 0.22f).coerceAtLeast(11f * density)
        val unitPaint = textPaint(unitSize, unitColor, bold = false)
        if (transparent) unitPaint.setShadowLayer(5f, 0f, 2f, Color.argb(160, 0, 0, 0))

        if (small && w > h * 1.5f) {
            // Short wide strip (2x1): number and unit side by side.
            val numberWidth = numberPaint.measureText(numberText)
            val unitWidth = unitPaint.measureText("كم/ساعة")
            val total = numberWidth + unitWidth + 10f * density
            val startX = (w - total) / 2f
            val baseline = h / 2f + fontSize * 0.36f
            numberPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(numberText, startX, baseline, numberPaint)
            unitPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(
                "كم/ساعة", startX + numberWidth + 10f * density,
                baseline, unitPaint
            )
            return
        }

        val blockHeight = fontSize + unitSize * 1.5f
        val top = (mainHeight - blockHeight) / 2f
        canvas.drawText(numberText, centerX, top + fontSize * 0.92f, numberPaint)
        canvas.drawText(
            "كم / ساعة", centerX,
            top + fontSize + unitSize * 1.35f, unitPaint
        )
    }

    private fun drawGauge(
        canvas: Canvas,
        w: Int,
        mainHeight: Float,
        density: Float,
        numberText: String,
        numberColor: Int,
        unitColor: Int,
        transparent: Boolean,
        lightText: Boolean
    ) {
        val cx = w / 2f
        val radius = min(w * 0.40f, mainHeight * 0.50f)
        val cy = mainHeight * 0.60f
        val stroke = (radius * 0.17f).coerceAtLeast(6f * density)
        val oval = RectF(cx - radius, cy - radius, cx + radius, cy + radius)

        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke
            strokeCap = Paint.Cap.ROUND
            color = if (transparent) {
                if (lightText) Color.argb(110, 255, 255, 255)
                else Color.argb(110, 16, 20, 24)
            } else {
                Color.rgb(43, 54, 66)
            }
        }
        canvas.drawArc(oval, 150f, 240f, false, trackPaint)

        val speed = if (SpeedState.running) SpeedState.speedKmh else 0f
        val fraction = (speed / 200f).coerceIn(0f, 1f)
        if (fraction > 0.004f) {
            val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = stroke
                strokeCap = Paint.Cap.ROUND
                color = when {
                    speed >= 120f -> RED
                    speed >= 80f -> AMBER
                    else -> GREEN
                }
            }
            canvas.drawArc(oval, 150f, 240f * fraction, false, arcPaint)
        }

        // Ticks every 20, labels every 50 when there is room.
        val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = unitColor
            strokeWidth = 2f * density
            strokeCap = Paint.Cap.ROUND
        }
        val labelSize = (radius * 0.16f).coerceIn(10f * density, 16f * density)
        val labelPaint = textPaint(labelSize, unitColor, bold = false)
        for (value in 0..200 step 20) {
            val angle = Math.toRadians(150.0 + 240.0 * value / 200.0)
            val inner = radius - stroke * 0.85f
            val outer = radius - stroke * 0.45f
            canvas.drawLine(
                cx + (inner * cos(angle)).toFloat(),
                cy + (inner * sin(angle)).toFloat(),
                cx + (outer * cos(angle)).toFloat(),
                cy + (outer * sin(angle)).toFloat(),
                tickPaint
            )
            if (value % 50 == 0 && radius > 62f * density) {
                val labelRadius = radius - stroke * 1.55f
                canvas.drawText(
                    value.toString(),
                    cx + (labelRadius * cos(angle)).toFloat(),
                    cy + (labelRadius * sin(angle)).toFloat() + labelSize * 0.36f,
                    labelPaint
                )
            }
        }

        var fontSize = radius * 0.78f
        val numberPaint = textPaint(fontSize, numberColor, bold = true)
        fontSize = fitTextSize(numberPaint, numberText, radius * 1.35f, fontSize)
        numberPaint.textSize = fontSize
        if (transparent) {
            numberPaint.setShadowLayer(7f, 0f, 3f, Color.argb(160, 0, 0, 0))
        }
        canvas.drawText(numberText, cx, cy + fontSize * 0.36f, numberPaint)
        val unitSize = (fontSize * 0.24f).coerceAtLeast(11f * density)
        val unitPaint = textPaint(unitSize, unitColor, bold = false)
        if (transparent) unitPaint.setShadowLayer(5f, 0f, 2f, Color.argb(160, 0, 0, 0))
        canvas.drawText("كم / ساعة", cx, cy + fontSize * 0.36f + unitSize * 1.5f, unitPaint)
    }

    /** Small gear in the top-right corner; the tap target sits over it. */
    private fun drawGear(
        canvas: Canvas,
        w: Int,
        density: Float,
        transparent: Boolean,
        lightText: Boolean
    ) {
        val r = 13f * density
        val cx = w - r - 7f * density
        val cy = r + 7f * density
        val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (transparent) {
                if (lightText) Color.argb(90, 0, 0, 0) else Color.argb(60, 255, 255, 255)
            } else {
                Color.rgb(32, 41, 51)
            }
        }
        canvas.drawCircle(cx, cy, r, circlePaint)
        val gearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (transparent && !lightText) BG else Color.rgb(199, 211, 223)
            strokeWidth = 2.2f * density
            strokeCap = Paint.Cap.ROUND
            style = Paint.Style.STROKE
        }
        for (i in 0 until 8) {
            val angle = Math.toRadians(i * 45.0)
            canvas.drawLine(
                cx + (r * 0.52f * cos(angle)).toFloat(),
                cy + (r * 0.52f * sin(angle)).toFloat(),
                cx + (r * 0.78f * cos(angle)).toFloat(),
                cy + (r * 0.78f * sin(angle)).toFloat(),
                gearPaint
            )
        }
        canvas.drawCircle(cx, cy, r * 0.34f, gearPaint)
    }

    /** Green = measuring, amber = sensing motion, grey = off. */
    private fun drawStatusDot(canvas: Canvas, h: Int, density: Float) {
        val r = 4.5f * density
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = when {
                SpeedState.gpsActive -> GREEN
                SpeedState.sleeping -> AMBER
                else -> Color.rgb(120, 132, 145)
            }
        }
        canvas.drawCircle(r + 9f * density, h - r - 9f * density, r, paint)
    }

    private fun shadowFor(lightText: Boolean): Int =
        if (lightText) Color.argb(170, 0, 0, 0) else Color.argb(140, 255, 255, 255)

    private fun textPaint(size: Float, color: Int, bold: Boolean): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size
            this.color = color
            textAlign = Paint.Align.CENTER
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }

    private fun fitTextSize(paint: Paint, text: String, maxWidth: Float, start: Float): Float {
        paint.textSize = start
        val measured = paint.measureText(text)
        return if (measured > maxWidth && measured > 0f) {
            start * maxWidth / measured
        } else {
            start
        }
    }
}
