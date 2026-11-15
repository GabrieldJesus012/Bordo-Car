package com.bordocar.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.bordocar.Prefs

/** Which dashboard the car screen shows, chosen on the phone or on the car (Ajustes). */
object Modes {
    val all = listOf("normal" to "Normal", "esportivo" to "Esportivo", "musica" to "Música", "estrada" to "Estrada")
    var cur by mutableStateOf("normal")
        private set
    private var loaded = false
    // Estrada is never picked by itself: opening the app (a new drive) starts on Normal if it was left on Estrada
    fun load(ctx: Context) { if (loaded) return; loaded = true; cur = Prefs(ctx).s("mode", "normal").takeIf { k -> all.any { it.first == k } && k != "estrada" } ?: "normal" }
    fun set(ctx: Context, key: String) { cur = key; Prefs(ctx).put("mode", key) }
    /** Estrada is offered only while there's a route (Waze / Google Maps navigating). */
    fun routeOn(now: Long = System.currentTimeMillis()) = com.bordocar.NavNotice.active(now)
    fun available(now: Long = System.currentTimeMillis()) = if (routeOn(now)) all else all.filter { it.first != "estrada" }
    private var lostAt = 0L
    /**
     * When the route ends with Estrada on, the choice goes back to Normal (after a few seconds, as Google Maps sometimes takes its
     * notice down for a moment), so the next route doesn't open Estrada by itself: it's only offered, to pick on the car or phone.
     */
    fun settle(ctx: Context, now: Long = System.currentTimeMillis()) {
        if (cur != "estrada" || routeOn(now)) { lostAt = 0L; return }
        if (lostAt == 0L) lostAt = now
        if (now - lostAt > 15_000L) { lostAt = 0L; set(ctx, "normal") }
    }
    /** The mode on the screen: Estrada shows as Normal while there's no route. */
    fun shown(now: Long = System.currentTimeMillis()) = if (cur == "estrada" && !routeOn(now)) "normal" else cur
    fun next(ctx: Context, now: Long = System.currentTimeMillis()) {
        val av = available(now)
        set(ctx, av[(av.indexOfFirst { it.first == shown(now) } + 1) % av.size].first)
    }
    fun name(key: String = shown()) = all.firstOrNull { it.first == key }?.second ?: "Normal"
}
