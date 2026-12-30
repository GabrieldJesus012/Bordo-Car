package com.bordocar

import android.content.Context

/**
 * What happened with the car screen the last times (Android Auto handed over the screen, the dashboard showed, or why it didn't),
 * shown in "Diagnóstico". Kept on the phone, as it's usually read after leaving the car, when Android may have closed the app.
 */
object CarLog {
    private const val KEY = "carlog"
    private const val MAX = 30

    @Synchronized
    fun add(ctx: Context, what: String) {
        android.util.Log.i("BordoCar", what)
        try {
            val time = java.text.SimpleDateFormat("dd/MM HH:mm:ss", java.util.Locale("pt", "BR")).format(java.util.Date())
            Prefs(ctx).put(KEY, (listOf("$time  $what") + entries(ctx)).take(MAX).joinToString("\n"))
        } catch (e: Exception) { }
    }

    fun entries(ctx: Context): List<String> = Prefs(ctx).s(KEY, "").split("\n").filter { it.isNotBlank() }

    /** An error in a few words: its kind, its message and the first line of Bordo Car it went through. */
    fun brief(e: Throwable): String {
        val at = e.stackTrace.firstOrNull { it.className.startsWith("com.bordocar") }?.let { " em ${it.fileName}:${it.lineNumber}" }.orEmpty()
        return e.javaClass.simpleName + (e.message?.let { ": " + it.replace("\n", " ").take(160) }.orEmpty()) + at
    }

    private var watching = false
    /** Notes a crash before the app closes (Android then carries on as usual). */
    fun watchCrashes(ctx: Context) {
        if (watching) return
        watching = true
        val app = ctx.applicationContext
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                add(app, "o app fechou com erro: " + brief(e))
                // (written now: the app is about to close)
                app.getSharedPreferences("bordo", Context.MODE_PRIVATE).edit().commit()
            } catch (x: Throwable) { }
            before?.uncaughtException(t, e)
        }
    }

    /** The versions of Android and Android Auto (some versions of Android Auto have black screen problems of their own). */
    fun versions(ctx: Context): String {
        val aa = try { ctx.packageManager.getPackageInfo("com.google.android.projection.gearhead", 0).versionName } catch (e: Exception) { null }
        return "Android ${android.os.Build.VERSION.RELEASE} · Android Auto ${aa ?: "?"} · Bordo Car ${BuildConfig.VERSION_NAME}"
    }
}
