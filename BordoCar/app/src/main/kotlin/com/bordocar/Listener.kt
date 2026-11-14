package com.bordocar

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Allowed under "notification access", this lets the dashboard show the music playing (from the music app's player) and the next
 * turn from Waze or Google Maps (from their navigation notice). Nothing is stored or sent anywhere; other apps' notifications are
 * ignored.
 */
class Listener : NotificationListenerService() {
    override fun onListenerConnected() {
        try { activeNotifications?.forEach { take(it) } } catch (e: Exception) { }
    }
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        WakeLog.posted(sbn.packageName)
        take(sbn)
    }
    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        // Maps sometimes takes the notice down and puts it back a moment later: only end the route if it doesn't come back soon
        if (sbn != null && sbn.key == NavNotice.key) NavNotice.removedAt = System.currentTimeMillis()
    }

    private fun take(sbn: StatusBarNotification) {
        val app = NavNotice.apps[sbn.packageName] ?: return
        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_ONGOING_EVENT == 0) return
        val x = n.extras ?: return
        val title = x.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val text = (x.getCharSequence(Notification.EXTRA_TEXT) ?: x.getCharSequence(Notification.EXTRA_BIG_TEXT))?.toString().orEmpty().trim()
        val sub = x.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty().trim()
        NavNotice.lastRaw = "$app · $title · $text · $sub"
        // a route starts with a turn instruction (it has a distance in it), not "Waze is running" and the like; after that, the same
        // notice keeps the card up even when it has no distance (a long straight: "Siga pela BR-343", "Continue em frente")
        if (NavNotice.removedAt > 0L && System.currentTimeMillis() - NavNotice.removedAt > 8_000L) NavNotice.clear()   // that route ended
        val sameRoute = sbn.key == NavNotice.key && NavNotice.title.isNotBlank()
        if (!Regex("\\d").containsMatchIn(title + text) && !sameRoute) return
        if (title.isBlank() && text.isBlank()) { NavNotice.at = System.currentTimeMillis(); NavNotice.removedAt = 0L; return }
        val icon: Bitmap? = try {
            n.getLargeIcon()?.loadDrawable(this)?.let { d ->
                val w = d.intrinsicWidth.coerceIn(1, 256); val h = d.intrinsicHeight.coerceIn(1, 256)
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b -> val c = android.graphics.Canvas(b); d.setBounds(0, 0, w, h); d.draw(c) }
            }
        } catch (e: Exception) { null }
        NavNotice.pkg = sbn.packageName
        NavNotice.key = sbn.key
        NavNotice.removedAt = 0L
        NavNotice.app = app
        if (!sameRoute) {
            val now = System.currentTimeMillis()
            NavNotice.startedAt = now
            // a destination chosen in Bordo Car is this route's only when it was chosen just before it started; an older one is of
            // another trip (a route started in Waze itself afterwards showed "2 km left" to the old place while Waze said 16)
            if (NavNotice.target != null && now - NavNotice.targetAt > 3 * 60_000L) { NavNotice.target = null; MapRoute.clear() }
        }
        // Waze puts the song playing (from Spotify) in that small line: that isn't about the route
        val music = listOf(NowPlaying.artist, NowPlaying.title).filter { it.length >= 3 }
        val subRoute = if (music.any { m -> sub.contains(m, ignoreCase = true) || m.contains(sub.trim(), ignoreCase = true) && sub.trim().length >= 3 }) "" else sub
        NavNotice.title = title.ifBlank { text }; NavNotice.text = if (title.isBlank()) "" else text; NavNotice.sub = subRoute
        if (icon != null || !sameRoute) { NavNotice.icon = icon; NavNotice.iconKind = icon?.let { arrowKind(it) } }
        NavNotice.at = System.currentTimeMillis()
    }
}

/** The next turn, as Waze or Google Maps shows it in its navigation notice (empty when neither is navigating). */
object NavNotice {
    val apps = mapOf("com.waze" to "Waze", "com.google.android.apps.maps" to "Google Maps")
    var pkg = ""
    /** Which notice the route is in, and when it was taken down (0 = it's up). */
    var key = ""
    /** When this route started (first notice of it). */
    @Volatile var startedAt = 0L
    /** Where the route goes, when it was started from Bordo Car (Casa, Trabalho, a favourite, a search), and how far it was then. */
    @Volatile var target: LL? = null
    @Volatile var targetFromM = 0.0
    @Volatile var targetAt = 0L
    @Volatile var removedAt = 0L
    var app by mutableStateOf("")
    var title by mutableStateOf("")
    var text by mutableStateOf("")
    var sub by mutableStateOf("")
    var icon by mutableStateOf<Bitmap?>(null)
    /** The way of the turn read from the notice's arrow picture (Waze only writes the distance and the street, not the way). */
    @Volatile var iconKind: String? = null
    var at by mutableLongStateOf(0L)
    /** The last navigation notice seen, as it came (shown on the phone, to check what Waze / Maps send). */
    var lastRaw by mutableStateOf("")
    fun active(now: Long = System.currentTimeMillis()): Boolean {
        if (removedAt > 0L && now - removedAt > 8_000L) return false
        return title.isNotBlank() && now - at < 30 * 60_000L
    }
    /** The distance to the turn ("350 m", "1,2 km"), to show standing still, and the rest of the instruction (which may scroll). */
    fun split(title: String, text: String): Pair<String?, String> {
        val re = Regex("(\\d+(?:[.,]\\d+)?)\\s*(km|m)\\b", RegexOption.IGNORE_CASE)
        for ((src, other) in listOf(title to text, text to title)) {
            val m = re.find(src) ?: continue
            val dist = m.value.replace(Regex("\\s+"), " ")
            val rest = src.removeRange(m.range).replace(Regex("^[\\s·•,:\\-–]+|[\\s·•,:\\-–]+$"), "").replace(Regex("\\b(em|in)\\s*$"), "").trim()
            return dist to listOf(rest, other).filter { it.isNotBlank() }.joinToString(" · ")
        }
        return null to listOf(title, text).filter { it.isNotBlank() }.joinToString(" · ")
    }
    fun clear() { pkg = ""; key = ""; removedAt = 0L; app = ""; title = ""; text = ""; sub = ""; icon = null; iconKind = null; at = 0L }
}

/** The arrow of a turn picture as a [n]×[n] grid (true = the arrow), or null when it doesn't look like one. */
fun arrowMask(b: Bitmap, n: Int = 24): Array<BooleanArray>? = try {
    val s = Bitmap.createScaledBitmap(b, n, n, true)
    val px = IntArray(n * n); s.getPixels(px, 0, n, 0, 0, n, n)
    // drawn over transparency (the usual): the arrow is what's opaque; otherwise what differs from the corner's colour
    val clear = px.count { android.graphics.Color.alpha(it) < 40 } > n * n / 5
    val c0 = px[0]
    fun diff(c: Int) = Math.abs(android.graphics.Color.red(c) - android.graphics.Color.red(c0)) + Math.abs(android.graphics.Color.green(c) - android.graphics.Color.green(c0)) +
        Math.abs(android.graphics.Color.blue(c) - android.graphics.Color.blue(c0))
    val m = Array(n) { y -> BooleanArray(n) { x -> val c = px[y * n + x]; if (clear) android.graphics.Color.alpha(c) > 120 else diff(c) > 150 } }
    val on = m.sumOf { r -> r.count { it } }
    if (on < n * n / 40 || on > n * n * 7 / 10) null else m
} catch (e: Exception) { null }

/**
 * Which way the arrow turns: for "↱" the top of the arrow lies to the right of its foot, for "↰" to the left; a straight one is even.
 * Only right / left (and slight) are told: a roundabout or a U-turn picture gives null.
 */
fun arrowKind(b: Bitmap): String? {
    val m = arrowMask(b) ?: return null
    val n = m.size
    val ys = (0 until n).filter { y -> m[y].any { it } }; if (ys.size < 4) return null
    val xs = (0 until n).filter { x -> (0 until n).any { y -> m[y][x] } }
    val bw = (xs.last() - xs.first() + 1).toDouble(); val bh = ys.last() - ys.first() + 1
    fun cx(rows: IntRange): Double? {
        var sum = 0.0; var k = 0
        for (y in rows) for (x in 0 until n) if (m[y][x]) { sum += x; k++ }
        return if (k == 0) null else sum / k
    }
    val top = cx(ys.first()..(ys.first() + bh / 3)) ?: return null
    val foot = cx((ys.last() - bh / 3)..ys.last()) ?: return null
    val d = (top - foot) / bw
    // a ring (Waze's roundabout): even, about as wide as tall, half filled (the destination pin is almost all filled, an arrow little)
    val fill = m.sumOf { r -> r.count { it } } / (bw * bh)
    if (Math.abs(d) < 0.12 && bw / bh in 0.8..1.25 && fill in 0.3..0.62) return "rotatoria"
    return when {
        d > 0.28 -> "direita"
        d > 0.12 -> "leve-direita"
        d < -0.28 -> "esquerda"
        d < -0.12 -> "leve-esquerda"
        else -> null
    }
}

/** What's playing in the music app (Spotify, YouTube Music...), read once a second while the dashboard shows. */
object NowPlaying {
    var allowed by mutableStateOf(false)
    var title by mutableStateOf("")
    var artist by mutableStateOf("")
    var app by mutableStateOf("")
    var art by mutableStateOf<Bitmap?>(null)
    var playing by mutableStateOf(false)
    var position by mutableLongStateOf(0L)
    var duration by mutableLongStateOf(0L)

    private val names = mapOf(
        "com.spotify.music" to "Spotify", "com.google.android.apps.youtube.music" to "YouTube Music", "com.deezer.android.app" to "Deezer",
        "com.amazon.mp3" to "Amazon Music", "com.apple.android.music" to "Apple Music", "com.google.android.youtube" to "YouTube",
        "com.soundcloud.android" to "SoundCloud", "br.com.globo.globoplay" to "Globoplay",
    )

    fun isAllowed(ctx: Context): Boolean = try {
        androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)
    } catch (e: Exception) { false }

    private fun controller(ctx: Context): MediaController? = try {
        val m = ctx.getSystemService(MediaSessionManager::class.java)
        val list = m.getActiveSessions(ComponentName(ctx, Listener::class.java))
        list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: list.firstOrNull()
    } catch (e: Exception) { null }

    /** The buttons on the car screen: "prev", "play" (play / pause) and "next". */
    fun control(ctx: Context, what: String) {
        try {
            val c = controller(ctx) ?: return
            val t = c.transportControls
            when (what) {
                "prev" -> t.skipToPrevious()
                "next" -> t.skipToNext()
                else -> if (c.playbackState?.state == PlaybackState.STATE_PLAYING) t.pause() else t.play()
            }
            refresh(ctx)
        } catch (e: Exception) { }
    }

    fun refresh(ctx: Context) {
        allowed = isAllowed(ctx)
        if (!allowed) return
        val c = controller(ctx)
        if (c == null) { title = ""; artist = ""; art = null; playing = false; app = ""; position = 0L; duration = 0L; return }
        val md = c.metadata
        title = md?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        artist = (md?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)).orEmpty()
        val bmp = md?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: md?.getBitmap(MediaMetadata.METADATA_KEY_ART) ?: md?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        if (bmp !== art) art = bmp
        duration = md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val st = c.playbackState
        playing = st?.state == PlaybackState.STATE_PLAYING
        position = if (st == null) 0L else if (playing && st.lastPositionUpdateTime > 0)
            st.position + ((android.os.SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong()
        else st.position
        app = names[c.packageName] ?: try {
            ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(c.packageName, 0)).toString()
        } catch (e: Exception) { "Música" }
    }
}
