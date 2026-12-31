package com.bordocar

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import androidx.car.app.notification.CarAppExtender
import androidx.car.app.notification.CarNotificationManager
import androidx.car.app.notification.CarPendingIntent
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.util.Locale

/**
 * Bordo Car's notices on the car screen, over Google Maps, Waze or the music: the summary at the end of a trip
 * and the phone's battery running low. On the phone they come in silently (nothing rings, the music isn't cut);
 * only the car shows them up front. A tap in the car opens Bordo Car.
 */
object Notices {
    /** key of the setting, title, explanation. */
    val kinds = listOf(
        Triple("nt_trip", "Resumo ao fim da viagem", "Km, tempo dirigindo, média, máxima e o gasto de combustível"),
        Triple("nt_battery", "Bateria do celular baixa", "Quando chega a $LOW% sem estar carregando"),
    )
    private const val LOW = 20
    private const val CH = "avisos_carro"
    private const val ID_TRIP = 51; private const val ID_BATTERY = 53; private const val ID_TEST = 54
    private val BR = Locale("pt", "BR")

    fun on(ctx: Context, key: String) = Prefs(ctx).b(key, true)

    // ---------------------------------------------------------------- the trip

    /** One or more trips in a row: a long stop in traffic with a route on ends a trip, but it isn't the end of the journey. */
    class Journey(val dist: Double, val moving: Long, val max: Int) {
        operator fun plus(o: Journey) = Journey(dist + o.dist, moving + o.moving, maxOf(max, o.max))
        val average: Int get() = if (moving > 0) Math.round(dist / moving * 3.6).toInt() else 0
    }
    private var waiting: Journey? = null

    fun tripEnded(t: Trip, max: Int) { val j = Journey(t.dist, t.moving, max); waiting = waiting?.plus(j) ?: j }

    fun summary(j: Journey, todayM: Double, perKm: Double?): Pair<String, String> =
        "Viagem: ${PanelArt.km(j.dist)} km em ${PanelArt.time(j.moving)}" to
            listOfNotNull("Média ${j.average} km/h", if (j.max > 0) "máxima ${j.max}" else null,
                perKm?.let { "cerca de R$ " + String.format(BR, "%.2f", it * j.dist / 1000.0) + " de combustível" },
                if (todayM > j.dist + 500) "hoje ${PanelArt.km(todayM)} km" else null).joinToString(" · ")

    private fun postTrip(ctx: Context) {
        val j = waiting ?: return
        waiting = null
        if (j.dist < 1000 || !on(ctx, "nt_trip")) return
        val (title, text) = summary(j, Drive.today().first, Fuel.month(ctx).third)
        post(ctx, ID_TRIP, title, text, PanelArt.badge("${j.average}", "MÉDIA", j.average / 130f))
    }

    // ---------------------------------------------------------------- while driving

    private var batteryTold = false

    /** The car connected. */
    fun begin() { waiting = null; batteryTold = false }

    /** Every 10 seconds with the car connected. */
    fun tick(ctx: Context) = try {
        // the trip is over once it's stopped with no route on (otherwise it's traffic, or a stop on the way)
        if (waiting != null && Drive.current() == null && !NavNotice.active()) postTrip(ctx)
        battery(ctx)
    } catch (e: Exception) { CarLog.add(ctx, "aviso falhou: " + CarLog.brief(e)) }

    /** The car disconnected (after the trip was ended): the summary goes to the phone. */
    fun end(ctx: Context) { try { postTrip(ctx) } catch (e: Exception) { CarLog.add(ctx, "aviso falhou: " + CarLog.brief(e)) } }

    private fun battery(ctx: Context) {
        val m = ctx.getSystemService(BatteryManager::class.java) ?: return
        val pct = m.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (pct !in 1..100) return
        if (m.isCharging || pct > LOW + 10) { batteryTold = false; return }
        if (pct > LOW || batteryTold) return
        batteryTold = true
        if (on(ctx, "nt_battery")) post(ctx, ID_BATTERY, "Bateria do celular em $pct%", "Coloque para carregar, para não perder a rota.", PanelArt.badge("$pct", "BATERIA", pct / 100f))
    }

    /** A made-up notice in [seconds], to see it over Maps or Waze in the car. */
    fun test(ctx: Context, seconds: Int = 10) {
        val app = ctx.applicationContext
        Handler(Looper.getMainLooper()).postDelayed({
            val j = Journey(96_400.0, 5_100L, 104)
            val (title, text) = summary(j, 0.0, null)
            post(app, ID_TEST, "Exemplo · $title", text, PanelArt.badge("${j.average}", "MÉDIA", j.average / 130f))
        }, seconds * 1000L)
    }

    // ---------------------------------------------------------------- sending it

    fun allowed(ctx: Context) = NotificationManagerCompat.from(ctx).areNotificationsEnabled()

    private fun post(ctx: Context, id: Int, title: String, text: String, picture: Bitmap) {
        try {
            val nm = CarNotificationManager.from(ctx)
            nm.createNotificationChannel(NotificationChannelCompat.Builder(CH, NotificationManager.IMPORTANCE_LOW).setName("Avisos no carro").build())
            val phone = android.app.PendingIntent.getActivity(ctx, id, Intent(ctx, MainActivity::class.java), android.app.PendingIntent.FLAG_IMMUTABLE)
            val car = CarPendingIntent.getCarApp(ctx, id, Intent().setComponent(ComponentName(ctx, com.bordocar.car.BordoCarService::class.java)), android.app.PendingIntent.FLAG_UPDATE_CURRENT)
            val n = NotificationCompat.Builder(ctx, CH).setSmallIcon(R.drawable.ic_stat).setContentTitle(title).setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setLargeIcon(picture).setColor(0xFFE5262E.toInt())
                .setContentIntent(phone).setAutoCancel(true)
                .extend(CarAppExtender.Builder().setContentTitle(title).setContentText(text).setLargeIcon(picture).setContentIntent(car)
                    .setImportance(NotificationManager.IMPORTANCE_HIGH).build())
            // (taken down first, so the car shows it up front again instead of quietly changing the one before)
            nm.cancel(id)
            nm.notify(id, n)
            CarLog.add(ctx, if (allowed(ctx)) "aviso enviado: $title" else "aviso não enviado: falta a permissão de notificações")
        } catch (e: Exception) { CarLog.add(ctx, "aviso falhou: " + CarLog.brief(e)) }
    }
}
