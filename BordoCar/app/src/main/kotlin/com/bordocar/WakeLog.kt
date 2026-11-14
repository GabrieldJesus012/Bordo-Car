package com.bordocar

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter

/**
 * Notes each time the phone's screen comes on while the car is connected, and which app had just put up a notification (only the
 * app's name, never what it said): to find what keeps lighting the screen with the phone locked. Shown in "Diagnóstico".
 */
object WakeLog {
    @Volatile var lastPkg = ""
    @Volatile var lastAt = 0L
    /** When Bordo Car itself last opened a route over the lock screen (that one lights the screen on purpose). */
    @Volatile var ownAt = 0L
    val entries = java.util.concurrent.CopyOnWriteArrayList<String>()

    fun posted(pkg: String) { lastPkg = pkg; lastAt = System.currentTimeMillis() }

    private var receiver: BroadcastReceiver? = null

    fun start(ctx: Context) {
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { if (i.action == Intent.ACTION_SCREEN_ON) note(c) }
        }
        try { ctx.applicationContext.registerReceiver(r, IntentFilter(Intent.ACTION_SCREEN_ON)); receiver = r } catch (e: Exception) { }
    }

    fun stop(ctx: Context) {
        val r = receiver ?: return
        try { ctx.applicationContext.unregisterReceiver(r) } catch (e: Exception) { }
        receiver = null
    }

    private fun note(c: Context) {
        val now = System.currentTimeMillis()
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale("pt", "BR")).format(java.util.Date(now))
        val why = when {
            ownAt > 0 && now - ownAt < 5_000L -> "o Bordo abrindo a rota (toque no carro)"
            lastAt > 0 && now - lastAt < 4_000L -> "aviso de ${label(c, lastPkg)} há ${"%.1f".format((now - lastAt) / 1000.0)} s"
            else -> "sem aviso antes (outro motivo)"
        }
        entries.add(0, "$time  $why")
        while (entries.size > 12) entries.removeAt(entries.size - 1)
    }

    private fun label(c: Context, pkg: String): String = when (pkg) {
        "com.waze" -> "Waze"
        "com.google.android.apps.maps" -> "Google Maps"
        "com.bordocar.app" -> "Bordo Car"
        else -> try { c.packageManager.getApplicationLabel(c.packageManager.getApplicationInfo(pkg, 0)).toString() } catch (e: Exception) { pkg }
    }
}
