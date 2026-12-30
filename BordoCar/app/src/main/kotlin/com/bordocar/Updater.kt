package com.bordocar

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.lifecycle.withResumed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Updates the app from inside it, the same way as PreFinanças: compares with the newest version (ultima.json, which the GitHub build
 * puts next to the APK), downloads it and opens Android's own install screen.
 */
object Updater {
    class Version(val code: Int, val name: String, val news: String)

    private val base get() = "https://github.com/${BuildConfig.UPDATE_REPO}/releases/download/app"
    /** False in a build made outside GitHub: it doesn't know where to look. */
    val available: Boolean get() = BuildConfig.UPDATE_REPO.isNotBlank()

    /** What's going on, shown at the top of the screen and under the button ("" = nothing). */
    var status by mutableStateOf("")
    var busy by mutableStateOf(false)
        private set
    /** The new version being offered (the question on the screen), or null. */
    var offer by mutableStateOf<Version?>(null)

    fun parse(json: String): Version = org.json.JSONObject(json).let { Version(it.getInt("codigo"), it.getString("versao"), it.optString("novidades").trim()) }

    /** The newer version, or null when this one is the newest. Throws when it can't be looked up (no internet). */
    private suspend fun find(): Version? = withContext(Dispatchers.IO) { parse(httpGet("$base/ultima.json")) }.takeIf { it.code > BuildConfig.VERSION_CODE }

    /** The button. */
    suspend fun check() {
        if (busy) return
        busy = true; status = "Procurando…"
        try {
            offer = find()
            status = if (offer == null) "Você já está com a versão mais nova." else ""
        } catch (e: Exception) { status = "Não foi possível procurar a atualização. Confira a internet e tente de novo." }
        finally { busy = false }
    }

    /** When the app opens: offers the new version, unless you've already said "Depois" to it or the phone is connected to the car. */
    suspend fun checkOnOpen(ctx: Context) {
        if (!available || busy || offer != null || DriveService.running) return
        val v = try { find() } catch (e: Exception) { null } ?: return
        if (!busy && Prefs(ctx).s("updateLater", "") != v.name) offer = v
    }

    fun later(ctx: Context) { offer?.let { Prefs(ctx).put("updateLater", it.name) }; offer = null }

    /** Downloads the new version and opens Android's install screen (it asks before installing, and keeps your data). */
    suspend fun install(act: ComponentActivity) {
        offer = null
        if (busy) return
        if (!act.packageManager.canRequestPackageInstalls()) {
            status = "Permita que o Bordo Car instale apps, volte e toque em Procurar atualização de novo."
            try { act.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${act.packageName}"))) } catch (e: Exception) { }
            return
        }
        busy = true; status = "Baixando a atualização…"
        try {
            val apk = file(act)
            withContext(Dispatchers.IO) { download("$base/BordoCar.apk", apk) }
            val uri = FileProvider.getUriForFile(act, act.packageName + ".fileprovider", apk)
            // (Android ignores it from the background: if you went to another app meanwhile, it opens when you come back)
            act.lifecycle.withResumed {
                act.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }
            status = ""
        } catch (e: kotlinx.coroutines.CancellationException) { status = ""; throw e }
        catch (e: Exception) { status = "Não foi possível baixar a atualização. Confira a internet e tente de novo." }
        finally { busy = false }
    }

    private fun file(ctx: Context) = File(File(ctx.cacheDir, "atualizacao").apply { mkdirs() }, "BordoCar.apk")

    /** Frees the space of an update already installed (left for an hour, as the install screen may still be reading it). */
    fun tidy(ctx: Context) {
        try { file(ctx).let { if (!busy && it.exists() && System.currentTimeMillis() - it.lastModified() > 3_600_000L) it.delete() } } catch (e: Exception) { }
    }

    private fun download(url: String, to: File) {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        try {
            if (c.responseCode != 200) throw IOException("Resposta ${c.responseCode}")
            val total = c.contentLengthLong
            var done = 0L; var last = -1
            c.inputStream.use { input -> to.outputStream().use { out ->
                val part = ByteArray(65_536)
                while (true) {
                    val n = input.read(part); if (n < 0) break
                    out.write(part, 0, n); done += n
                    val pct = if (total > 0) (done * 100 / total).toInt() else 0
                    if (pct != last) { last = pct; status = "Baixando a atualização… $pct%" }
                }
            } }
            if (total > 0 && done != total) throw IOException("Arquivo incompleto")
        } finally { c.disconnect() }
    }
}
