package com.bordocar

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.RemoteViews

/**
 * The sporty panel as a widget for the phone's home screen: live while the car is connected (speed, limit, this trip), the day's and
 * the month's figures otherwise. It's an ordinary Android widget, which is what Google announced for Android Auto's screen.
 */
class PanelWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, m: AppWidgetManager, ids: IntArray) = draw(ctx, m, ids)
    override fun onAppWidgetOptionsChanged(ctx: Context, m: AppWidgetManager, id: Int, o: Bundle) = draw(ctx, m, intArrayOf(id))

    companion object {
        private var lastAt = 0L
        private fun ids(ctx: Context, m: AppWidgetManager) = m.getAppWidgetIds(ComponentName(ctx, PanelWidget::class.java))

        /** Called with each GPS fix: redraws at most every 2 seconds. */
        fun live(ctx: Context) { val now = System.currentTimeMillis(); if (now - lastAt >= 2_000L) { lastAt = now; refresh(ctx) } }

        fun refresh(ctx: Context) {
            try { val m = AppWidgetManager.getInstance(ctx) ?: return; val a = ids(ctx, m); if (a.isNotEmpty()) draw(ctx, m, a) } catch (e: Exception) { }
        }

        /** Android's "add this widget" window; false when the phone's launcher doesn't have one. */
        fun add(ctx: Context): Boolean = try {
            val m = AppWidgetManager.getInstance(ctx)
            m.isRequestPinAppWidgetSupported && m.requestPinAppWidget(ComponentName(ctx, PanelWidget::class.java), null, null)
        } catch (e: Exception) { false }

        private fun draw(ctx: Context, m: AppWidgetManager, ids: IntArray) {
            val v = PanelArt.data(ctx)
            val dens = ctx.resources.displayMetrics.density
            for (id in ids) {
                val o = m.getAppWidgetOptions(id)
                // (upright phone: the least width with the most height)
                val wDp = (o?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH) ?: 0).let { if (it > 0) it else 300 }
                val hDp = (o?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT) ?: 0).let { if (it > 0) it else 130 }
                val d = minOf(dens, 800f / wDp, 800f / hDp)
                val r = RemoteViews(ctx.packageName, R.layout.widget_panel)
                r.setImageViewBitmap(R.id.panel, PanelArt.panel((wDp * d).toInt().coerceAtLeast(1), (hDp * d).toInt().coerceAtLeast(1), d, v))
                r.setContentDescription(R.id.panel, if (v.live) "Bordo Car: ${v.kmh} km/h, hoje ${PanelArt.km(v.todayM)} km" else "Bordo Car: hoje ${PanelArt.km(v.todayM)} km, este mês ${PanelArt.km(v.monthM)} km")
                r.setOnClickPendingIntent(R.id.panel, PendingIntent.getActivity(ctx, 60, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
                m.updateAppWidget(id, r)
            }
        }
    }
}
