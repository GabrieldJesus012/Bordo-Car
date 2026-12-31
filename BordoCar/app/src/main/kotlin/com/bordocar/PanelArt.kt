package com.bordocar

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import java.util.Locale

/**
 * The look of Esportivo (black, red lights, big slanted numbers) drawn as a picture: for the widget and for the notices on the car
 * screen, where the real dashboard can't run.
 */
object PanelArt {
    private val BR = Locale("pt", "BR")
    private val RED = Color.parseColor("#E5262E")
    private val SOFT = Color.parseColor("#CFCFD4")
    private val GREY = Color.parseColor("#8A8A90")

    /** [live]: driving now (the speed is current); otherwise the picture shows the day's figures. */
    class Data(
        val live: Boolean, val kmh: Int = 0, val limit: Int? = null, val max: Int = 0, val heading: Double? = null,
        val tripM: Double = 0.0, val tripS: Long = 0L, val todayM: Double = 0.0, val todayTrips: Int = 0,
        val monthM: Double = 0.0, val kml: Double? = null, val lastM: Double? = null, val lastS: Long = 0L,
    )

    /** The figures of now. */
    fun data(ctx: Context): Data {
        Drive.init(ctx)
        val live = DriveService.running && System.currentTimeMillis() - Drive.lastFixAt < 10_000L
        if (live) {
            val cur = Drive.current()
            return Data(true, Math.round((Drive.speed * 3.6).coerceAtLeast(0.0)).toInt(), Limits.kmh, Drive.tripMax, Drive.heading,
                cur?.first ?: 0.0, cur?.second ?: 0L, Drive.today().first)
        }
        val last = Drive.trips().firstOrNull()
        return Data(false, todayM = Drive.today().first, todayTrips = Drive.todayTrips(), monthM = Drive.month().first, kml = Fuel.month(ctx).second,
            lastM = last?.dist, lastS = last?.moving ?: 0L)
    }

    fun km(m: Double): String = if (m < 50) "0" else if (m < 99_950) String.format(BR, "%.1f", m / 1000.0) else String.format(BR, "%,d", Math.round(m / 1000.0))
    fun time(s: Long): String { val m = s / 60; return if (m < 60) "$m min" else "${m / 60} h ${"%02d".format(m % 60)}" }
    fun cardinal(deg: Double): String = listOf("N", "NE", "L", "SE", "S", "SO", "O", "NO")[(((deg % 360) + 360) % 360 / 45.0 + 0.5).toInt() % 8]

    private fun paint(size: Float, colour: Int, bold: Boolean = false, slant: Boolean = false, spacing: Float = 0f) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size; color = colour; letterSpacing = spacing
        typeface = Typeface.create(Typeface.SANS_SERIF, if (bold && slant) Typeface.BOLD_ITALIC else if (bold) Typeface.BOLD else Typeface.NORMAL)
    }

    /** Text made smaller when it doesn't fit in [w]; returns its width. */
    private fun Canvas.text(s: String, x: Float, y: Float, w: Float, p: Paint): Float {
        val m = p.measureText(s)
        if (m > w && m > 0) p.textSize *= w / m
        drawText(s, x, y, p)
        return p.measureText(s)
    }

    private fun Canvas.back(w: Float, h: Float, corner: Float) {
        val r = RectF(0f, 0f, w, h)
        clipPath(Path().apply { addRoundRect(r, corner, corner, Path.Direction.CW) })
        drawColor(Color.BLACK)
        drawRect(r, Paint().apply { shader = RadialGradient(w * 0.3f, h * 0.55f, maxOf(w, h) * 0.6f, Color.parseColor("#55FF3B30"), Color.TRANSPARENT, Shader.TileMode.CLAMP) })
    }

    /** The row of lights: they come on with the speed, white to red. */
    private fun Canvas.lights(x: Float, y: Float, w: Float, h: Float, kmh: Int) {
        val n = 16; val gap = w * 0.012f; val each = (w - gap * (n - 1)) / n
        val on = (kmh / 130f * n).toInt().coerceIn(0, n)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        for (i in 0 until n) {
            p.color = if (i >= on) Color.parseColor("#2A1416") else if (i < n / 2) Color.parseColor("#FF6A4E") else RED
            val l = x + i * (each + gap)
            drawRoundRect(l, y, l + each, y + h, h / 2, h / 2, p)
        }
    }

    /** The panel [w] × [h] pixels, [d] pixels per dp. */
    fun panel(w: Int, h: Int, d: Float, v: Data): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val fw = w.toFloat(); val fh = h.toFloat()
        c.back(fw, fh, 20f * d)
        val pad = (fh * 0.1f).coerceIn(8f * d, 18f * d)
        val wide = fw / fh > 1.45f
        val leftW = if (wide) (fw - pad * 2) * 0.54f else fw - pad * 2
        var top = pad
        if (v.live) { val lh = (fh * 0.045f).coerceAtLeast(3f * d); c.lights(pad, top, fw - pad * 2, lh, v.kmh); top += lh + fh * 0.05f }
        val areaH = fh - top - pad
        val cap = (areaH * 0.11f).coerceIn(9f * d, 14f * d)
        // the big number
        c.text(if (v.live) "VELOCIDADE" else "HOJE", pad, top + cap, leftW, paint(cap, GREY, bold = true, spacing = 0.12f))
        val over = v.live && v.limit != null && v.kmh > v.limit
        val sub = cap * 1.25f
        val bigSpace = areaH - cap * 1.3f - sub * 1.5f
        val big = paint(bigSpace * (if (v.live) 1.18f else 1.02f), if (over) Color.parseColor("#FF5A4A") else Color.WHITE, bold = true, slant = true, spacing = -0.03f)
        val circle = if (v.live && v.limit != null) (areaH * 0.3f).coerceAtMost(46f * d) else 0f
        val number = if (v.live) "${v.kmh}" else km(v.todayM)
        // (the km have a comma, which hangs below the line)
        val base = top + cap * 1.3f + bigSpace * (if (v.live) 0.95f else 0.84f)
        val nw = c.text(number, pad, base, leftW - (if (circle > 0) circle + 8f * d else 0f), big)
        val under = if (v.live) "km/h" + (if (v.max > 0) " · MÁX ${v.max}" else "") else "km" + (if (v.todayTrips > 0) " · ${v.todayTrips} " + (if (v.todayTrips == 1) "viagem" else "viagens") else "")
        c.text(under, pad, fh - pad - sub * 0.15f, leftW, paint(sub, SOFT))
        if (circle > 0) {
            // the limit's sign
            val cx = (pad + nw + 10f * d + circle / 2).coerceAtMost(pad + leftW - circle / 2); val cy = top + cap * 1.5f + circle / 2
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            p.color = RED; c.drawCircle(cx, cy, circle / 2, p)
            p.color = Color.WHITE; c.drawCircle(cx, cy, circle * 0.38f, p)
            val t = paint(circle * 0.4f, Color.parseColor("#111111"), bold = true); val s = "${v.limit}"
            if (t.measureText(s) > circle * 0.62f) t.textSize *= circle * 0.62f / t.measureText(s)
            c.drawText(s, cx - t.measureText(s) / 2, cy - (t.ascent() + t.descent()) / 2, t)
        }
        if (!wide) return b
        // the figures on the right
        val x = pad + leftW + pad * 0.9f; val rw = fw - pad - x
        c.drawRect(x - pad * 0.6f, top + areaH * 0.04f, x - pad * 0.6f + d, top + areaH * 0.96f, Paint().apply {
            shader = LinearGradient(0f, top, 0f, top + areaH, intArrayOf(Color.TRANSPARENT, RED, Color.TRANSPARENT), null, Shader.TileMode.CLAMP) })
        val rows = if (v.live) listOfNotNull("ESTA VIAGEM" to km(v.tripM) + " km" + (if (v.tripS >= 60) " · " + time(v.tripS) else ""), "HOJE" to km(v.todayM) + " km", v.heading?.let { "RUMO" to cardinal(it) })
                   else listOfNotNull("ESTE MÊS" to km(v.monthM) + " km", v.lastM?.let { "ÚLTIMA VIAGEM" to km(it) + " km · " + time(v.lastS) }, v.kml?.let { "CONSUMO" to String.format(BR, "%.1f km/l", it) })
        val rh = areaH / 3f
        rows.forEachIndexed { i, (l, t) ->
            val y = top + rh * i
            val lab = (rh * 0.27f).coerceAtMost(12f * d)
            c.text(l, x, y + lab, rw, paint(lab, GREY, bold = true, spacing = 0.1f))
            c.text(t, x, y + lab + rh * 0.5f, rw, paint((rh * 0.46f).coerceAtMost(24f * d), Color.WHITE, bold = true, slant = true))
        }
        return b
    }

    /** A square badge with one figure, for a notice: "74" "MÉDIA". */
    fun badge(number: String, label: String, fill: Float, size: Int = 256): Bitmap {
        val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(b); val s = size.toFloat()
        c.back(s, s, s * 0.2f)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = s * 0.06f; strokeCap = Paint.Cap.ROUND; color = Color.parseColor("#2A1416") }
        val r = RectF(s * 0.1f, s * 0.1f, s * 0.9f, s * 0.9f)
        c.drawArc(r, 135f, 270f, false, p)
        p.color = RED; if (fill > 0.01f) c.drawArc(r, 135f, 270f * fill.coerceIn(0f, 1f), false, p)
        val t = paint(s * 0.36f, Color.WHITE, bold = true, slant = true)
        if (t.measureText(number) > s * 0.58f) t.textSize *= s * 0.58f / t.measureText(number)
        c.drawText(number, (s - t.measureText(number)) / 2, s * 0.6f, t)
        val l = paint(s * 0.1f, SOFT, bold = true); c.drawText(label, (s - l.measureText(label)) / 2, s * 0.78f, l)
        return b
    }
}
