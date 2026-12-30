package com.bordocar

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.withResumed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Updates the app from inside it, the same way as PreFinanças: compares with the newest version (ultima.json, which the GitHub build
 * puts next to the APK), downloads it and hands over to AAEnabler, which installs it so that Android Auto accepts it.
 */
object Updater {
    class Version(val code: Int, val name: String, val news: String)

    private const val ENABLER = "com.aaenabler.app"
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

    /**
     * Downloads the new version to the phone's Downloads and opens AAEnabler, which installs it: Android Auto looks at who installed
     * an app, and an update put in by Android's own install screen makes it drop Bordo Car.
     */
    suspend fun update(act: ComponentActivity) {
        val v = offer ?: return
        offer = null
        if (busy) return
        if (Build.VERSION.SDK_INT < 29) {   // (older Androids: the browser saves it to Downloads)
            try { act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$base/BordoCar.apk"))); status = "Quando o download terminar, abra o AAEnabler e escolha o BordoCar.apk." }
            catch (e: Exception) { status = "Não foi possível abrir o download." }
            return
        }
        busy = true; status = "Baixando a atualização…"
        try {
            val name = "BordoCar-${v.name}.apk"
            withContext(Dispatchers.IO) { saveToDownloads(act, name) }
            // (Android ignores it from the background: if you went to another app meanwhile, it opens when you come back)
            act.lifecycle.withResumed {
                val open = act.packageManager.getLaunchIntentForPackage(ENABLER)
                status = (if (open != null) "Salvo em Downloads. No AAEnabler" else "Salvo em Downloads. Abra o AAEnabler (não achei ele neste celular)") +
                    ": toque em Select local APK, escolha $name e toque em Install app."
                if (open != null) try { act.startActivity(open); android.widget.Toast.makeText(act, "Escolha $name em Downloads", android.widget.Toast.LENGTH_LONG).show() } catch (e: Exception) { }
            }
        } catch (e: kotlinx.coroutines.CancellationException) { status = ""; throw e }
        catch (e: Exception) { status = "Não foi possível baixar a atualização. Confira a internet e tente de novo." }
        finally { busy = false }
    }

    /** Who installed Bordo Car, as Android recorded it (what Android Auto looks at). */
    fun installedBy(ctx: Context): String {
        val p = try {
            if (Build.VERSION.SDK_INT >= 30) ctx.packageManager.getInstallSourceInfo(ctx.packageName).installingPackageName
            else @Suppress("DEPRECATION") ctx.packageManager.getInstallerPackageName(ctx.packageName)
        } catch (e: Exception) { null }
        return when (p) {
            null -> "não informado"
            "com.android.vending" -> "Play Store (é o que o AAEnabler registra)"
            "com.google.android.packageinstaller", "com.android.packageinstaller" -> "instalador comum do Android"
            else -> p
        }
    }

    @RequiresApi(29)
    private fun saveToDownloads(ctx: Context, name: String) {
        val all = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val cr = ctx.contentResolver
        // the updates downloaded before (only Bordo Car's own files can be seen here)
        try { cr.delete(all, MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?", arrayOf("BordoCar-%.apk")) } catch (e: Exception) { }
        val uri = cr.insert(all, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/vnd.android.package-archive")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: throw IOException("Downloads não aceitou o arquivo")
        try {
            (cr.openOutputStream(uri) ?: throw IOException("Downloads não abriu o arquivo")).use { download("$base/BordoCar.apk", it) }
            cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) { try { cr.delete(uri, null, null) } catch (x: Exception) { }; throw e }
    }

    private fun download(url: String, out: OutputStream) {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        try {
            if (c.responseCode != 200) throw IOException("Resposta ${c.responseCode}")
            val total = c.contentLengthLong
            var done = 0L; var last = -1
            c.inputStream.use { input ->
                val part = ByteArray(65_536)
                while (true) {
                    val n = input.read(part); if (n < 0) break
                    out.write(part, 0, n); done += n
                    val pct = if (total > 0) (done * 100 / total).toInt() else 0
                    if (pct != last) { last = pct; status = "Baixando a atualização… $pct%" }
                }
            }
            if (total > 0 && done != total) throw IOException("Arquivo incompleto")
        } finally { c.disconnect() }
    }
}
