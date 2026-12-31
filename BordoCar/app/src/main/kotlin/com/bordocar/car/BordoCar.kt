package com.bordocar.car

import android.app.Presentation
import android.content.Intent
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.widget.FrameLayout
import androidx.car.app.AppManager
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.validation.HostValidator
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.bordocar.CarLog
import com.bordocar.Drive
import com.bordocar.DriveService
import com.bordocar.Prefs
import com.bordocar.R
import com.bordocar.ui.CarTaps
import com.bordocar.ui.DashActions
import com.bordocar.ui.Dashboard

/**
 * Bordo Car on Android Auto: a dashboard, not a map. Android Auto only lets navigation apps draw their own screen, so it's listed
 * as one, but it never navigates itself: Casa, Trabalho, Postos and Buscar hand the destination to Waze or Google Maps (whichever
 * Android Auto uses), and the dashboard shows their next turn while they guide you.
 */
class BordoCarService : CarAppService() {
    // only Google's car hosts (Android Auto) may connect
    override fun createHostValidator(): HostValidator =
        HostValidator.Builder(applicationContext).addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample).build()
    override fun onCreateSession(): Session {
        CarLog.watchCrashes(this)
        CarLog.add(this, "conectou ao carro")
        return BordoSession()
    }
}

/** Hands a destination to the navigation app Android Auto uses (Waze or Google Maps): an address, a place name or "lat,lon". */
fun navigateTo(car: CarContext, q: String) {
    navNote = "tocou: ${q.trim().take(40)} (celular ${phoneState(car)})"
    val ll = q.trim().replace(" ", "")
    val uri = if (Regex("^-?\\d+(\\.\\d+)?,-?\\d+(\\.\\d+)?$").matches(ll)) "geo:$ll?q=$ll" else "geo:0,0?q=" + Uri.encode(q.trim())
    rememberTarget(car.applicationContext, ll, com.bordocar.Drive.pos)
    val pm = car.packageManager
    fun has(p: String) = try { pm.getPackageInfo(p, 0); true } catch (e: Exception) { false }
    val choice = Prefs(car).s("navapp", "waze")
    val order = (if (choice == "maps") listOf("com.google.android.apps.maps", "com.waze") else listOf("com.waze", "com.google.android.apps.maps")).filter { has(it) }
    val name = mapOf("com.waze" to "Waze", "com.google.android.apps.maps" to "Google Maps")
    // 1st: start the route in Waze / Google Maps on the phone (they then take over the car screen). Android Auto alone hands
    // "navigate to" to its default navigation app, which can be Bordo Car itself, so nothing happened.
    for (pkg in order) {
        if (openOnPhone(car.applicationContext, pkg, ll, q.trim())) {
            navNote = "abriu no ${name[pkg]} pelo celular"
            try { CarToast.makeText(car, "Abrindo no ${name[pkg]}…", CarToast.LENGTH_SHORT).show() } catch (x: Exception) { }
            try { car.startCarApp(Intent(CarContext.ACTION_NAVIGATE, Uri.parse(uri)).setPackage(pkg)) } catch (e: Exception) { }
            return
        }
    }
    for (pkg in order) {
        try {
            car.startCarApp(Intent(CarContext.ACTION_NAVIGATE, Uri.parse(uri)).setPackage(pkg))
            navNote = "abriu no ${name[pkg]} ($uri)"
            try { CarToast.makeText(car, "Abrindo no ${name[pkg]}…", CarToast.LENGTH_SHORT).show() } catch (x: Exception) { }
            return
        } catch (e: Exception) { navNote = "${name[pkg]} recusou: ${e.message ?: e.javaClass.simpleName}" }
    }
    try { car.startCarApp(Intent(CarContext.ACTION_NAVIGATE, Uri.parse(uri))); navNote = "abriu no app de navegação padrão ($uri)" }
    catch (e: Exception) {
        navNote = "não abriu: ${e.message ?: e.javaClass.simpleName}"
        try { CarToast.makeText(car, "Não consegui abrir o Waze ou o Google Maps", CarToast.LENGTH_LONG).show() } catch (x: Exception) { }
    }
}

/**
 * Remembers the destination (when it's a point) to show how much is left even when the app doesn't say it (Waze), and asks Mapbox
 * for the same route, to know where each turn is (the map of the turn, counting the streets).
 */
private fun rememberTarget(ctx: android.content.Context, ll: String, from: com.bordocar.LL?) {
    Regex("^(-?\\d+(?:\\.\\d+)?),(-?\\d+(?:\\.\\d+)?)$").find(ll)?.let { m ->
        val t = com.bordocar.LL(m.groupValues[1].toDouble(), m.groupValues[2].toDouble())
        com.bordocar.NavNotice.target = t; com.bordocar.NavNotice.targetAt = System.currentTimeMillis()
        com.bordocar.NavNotice.targetFromM = from?.let { com.bordocar.dist(it, t) } ?: 0.0
        com.bordocar.MapRoute.request(ctx, from, t)
    } ?: run { com.bordocar.NavNotice.target = null; com.bordocar.MapRoute.clear() }
}

/**
 * "Para onde?" on the phone: opens the route in the chosen app (Waze or Google Maps) and Bordo Car keeps the destination, the same
 * as starting it from the car. [from]: where you are (the GPS of the phone when the car one isn't running). Returns the app's name,
 * or null when neither opened.
 */
fun startRouteFromPhone(ctx: android.content.Context, q: String, from: com.bordocar.LL?): String? {
    val ll = q.trim().replace(" ", "")
    rememberTarget(ctx.applicationContext, ll, com.bordocar.Drive.pos ?: from)
    val point = Regex("^-?\\d+(\\.\\d+)?,-?\\d+(\\.\\d+)?$").matches(ll)
    val pm = ctx.packageManager
    fun has(p: String) = try { pm.getPackageInfo(p, 0); true } catch (e: Exception) { false }
    val order = (if (Prefs(ctx).s("navapp", "waze") == "maps") listOf("com.google.android.apps.maps", "com.waze") else listOf("com.waze", "com.google.android.apps.maps")).filter { has(it) }
    val name = mapOf("com.waze" to "Waze", "com.google.android.apps.maps" to "Google Maps")
    for (pkg in order) {
        val link = if (pkg == "com.waze") (if (point) "https://waze.com/ul?ll=$ll&navigate=yes" else "https://waze.com/ul?q=${Uri.encode(q.trim())}&navigate=yes")
                   else "google.navigation:q=" + (if (point) ll else Uri.encode(q.trim()))
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            navNote = "abriu no ${name[pkg]} pelo celular (Para onde?)"
            return name[pkg]
        } catch (e: Exception) { navNote = "${name[pkg]} recusou: ${e.javaClass.simpleName}" }
    }
    return null
}

/**
 * Opens the route in Waze / Google Maps on the phone. Android only lets an app open another one from the background while it shows
 * something over the other apps, so this needs "Sobrepor a outros apps" (asked on the phone) and puts up a 1-pixel window for a moment.
 */
private fun openOnPhone(ctx: android.content.Context, pkg: String, ll: String, q: String): Boolean {
    val point = Regex("^-?\\d+(\\.\\d+)?,-?\\d+(\\.\\d+)?$").matches(ll)
    val link = if (pkg == "com.waze") (if (point) "https://waze.com/ul?ll=$ll&navigate=yes" else "https://waze.com/ul?q=${Uri.encode(q)}&navigate=yes")
               else "google.navigation:q=" + (if (point) ll else Uri.encode(q))
    // with the phone's screen off or locked the trick below doesn't work (Android doesn't count a window nobody can see): a
    // full-screen notice opens a blank screen over the lock for an instant, and that opens the app
    if (phoneAsleep(ctx)) return viaLockScreen(ctx, pkg, link)
    if (!android.provider.Settings.canDrawOverlays(ctx)) { navNote = "falta a permissão \"Sobrepor a outros apps\" no celular"; return false }
    val wm = ctx.getSystemService(android.view.WindowManager::class.java)
    val dot = android.view.View(ctx)
    val lp = android.view.WindowManager.LayoutParams(1, 1, android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, android.graphics.PixelFormat.TRANSLUCENT)
    val shown = try { wm.addView(dot, lp); true } catch (e: Exception) { false }
    val ok = try {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
    } catch (e: Exception) { navNote = "o celular não abriu: ${e.javaClass.simpleName}"; false }
    if (shown) android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ try { wm.removeView(dot) } catch (e: Exception) { } }, 2000L)
    return ok
}

private fun phoneAsleep(ctx: android.content.Context): Boolean = try {
    !ctx.getSystemService(android.os.PowerManager::class.java).isInteractive || ctx.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
} catch (e: Exception) { false }

private fun phoneState(ctx: android.content.Context): String = try {
    val on = ctx.getSystemService(android.os.PowerManager::class.java).isInteractive
    val locked = ctx.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
    (if (on) "tela acesa" else "tela apagada") + (if (locked) ", bloqueado" else ", desbloqueado")
} catch (e: Exception) { "?" }

private fun viaLockScreen(ctx: android.content.Context, pkg: String, link: String): Boolean {
    val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
    if (android.os.Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
        navNote = "celular bloqueado e sem permissão de notificações"; return false
    }
    if (android.os.Build.VERSION.SDK_INT >= 34 && !nm.canUseFullScreenIntent()) {
        navNote = "celular bloqueado: falta liberar \"Notificações em tela cheia\" para o Bordo Car"; return false
    }
    return try {
        nm.createNotificationChannel(android.app.NotificationChannel("abrir_rota", "Abrir a rota com o celular bloqueado", android.app.NotificationManager.IMPORTANCE_HIGH))
        val i = Intent(ctx, com.bordocar.OpenRoute::class.java).putExtra("link", link).putExtra("pkg", pkg).putExtra("at", System.currentTimeMillis()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        nm.cancel(com.bordocar.OpenRoute.NOTE_ID)
        val pi = android.app.PendingIntent.getActivity(ctx, 7, i, android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
        val n = android.app.Notification.Builder(ctx, "abrir_rota").setSmallIcon(com.bordocar.R.drawable.ic_stat).setContentTitle("Abrindo a rota…")
            .setCategory(android.app.Notification.CATEGORY_NAVIGATION).setFullScreenIntent(pi, true).setAutoCancel(true).setOnlyAlertOnce(true).setTimeoutAfter(15_000L).build()
        nm.notify(com.bordocar.OpenRoute.NOTE_ID, n)
        navNote = "celular bloqueado: abrindo pela tela de bloqueio"
        true
    } catch (e: Exception) { navNote = "celular bloqueado e não abriu: ${e.javaClass.simpleName}"; false }
}

/** What happened the last times a destination was handed over (shown on the phone, to check). */
val navHistory = java.util.concurrent.CopyOnWriteArrayList<String>()
var navNote = ""
    set(v) {
        field = v
        navHistory.add(0, java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale("pt", "BR")).format(java.util.Date()) + "  " + v)
        while (navHistory.size > 10) navHistory.removeAt(navHistory.size - 1)
    }

class BordoSession : Session() {
    private lateinit var surface: DashSurface

    // Android Auto gave a "navigate to" back to Bordo Car (it was its default navigation app): note it, to check on the phone
    override fun onNewIntent(intent: Intent) {
        if (intent.action == CarContext.ACTION_NAVIGATE) navNote = "$navNote · o Android Auto devolveu o destino para o Bordo"
    }

    override fun onCreateScreen(intent: Intent): Screen {
        val app = carContext.applicationContext
        Drive.init(app)
        // back in the car: it's no longer parked anywhere
        com.bordocar.Parking.clear(app)
        // a notice left from a route opened earlier must not open anything (nor light the screen) later
        try { app.getSystemService(android.app.NotificationManager::class.java).cancel(com.bordocar.OpenRoute.NOTE_ID) } catch (e: Exception) { }
        // the GPS keeps counting while Waze or Maps is on the car screen
        DriveService.start(app)
        val screen = DashScreen(carContext)
        surface = DashSurface(carContext, object : DashActions {
            override fun home() = place(screen, "casa", "Casa")
            override fun work() = place(screen, "trabalho", "Trabalho")
            override fun fuel() = navigateTo(carContext, "posto de combustível")
            override fun favourites() { screen.screenManager.push(FavouritesScreen(carContext)) }
            override fun search() { screen.screenManager.push(SearchScreen(carContext, null)) }
        })
        try { carContext.getCarService(AppManager::class.java).setSurfaceCallback(surface) }
        catch (e: Exception) { CarLog.add(app, "o Android Auto recusou o pedido da tela: " + CarLog.brief(e)) }
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                // unplugged: the trip being driven is saved and the GPS rests
                DriveService.stop(app)
                surface.release()
            }
        })
        return screen
    }

    private fun place(screen: Screen, key: String, label: String) {
        val p = com.bordocar.Places.slot(carContext, key)
        if (p == null) screen.screenManager.push(SearchScreen(carContext, key to label)) else navigateTo(carContext, p.target)
    }
}

/** The car screen itself: only Android Auto's two small buttons (search and settings); the rest is the dashboard drawn on the surface. */
class DashScreen(carContext: CarContext) : Screen(carContext) {
    private fun icon(res: Int) = CarIcon.Builder(IconCompat.createWithResource(carContext, res)).build()
    override fun onGetTemplate(): Template {
        val strip = ActionStrip.Builder()
            .addAction(Action.Builder().setIcon(icon(R.drawable.ic_car_search)).setOnClickListener { screenManager.push(SearchScreen(carContext, null)) }.build())
            // switches between the dashboard's modes (Normal, Esportivo, Música, Estrada)
            .addAction(Action.Builder().setIcon(icon(R.drawable.ic_car_layout)).setOnClickListener {
                com.bordocar.ui.Modes.load(carContext); com.bordocar.ui.Modes.next(carContext)
                try { CarToast.makeText(carContext, "Painel: " + com.bordocar.ui.Modes.name(), CarToast.LENGTH_SHORT).show() } catch (e: Exception) { }
            }.build())
            .addAction(Action.Builder().setIcon(icon(R.drawable.ic_car_settings)).setOnClickListener { screenManager.push(SettingsScreen(carContext)) }.build())
            .build()
        // (some cars only pass taps on the screen to apps whose layout has the "move" button: it lets the dashboard's shortcuts work)
        val mapStrip = ActionStrip.Builder().addAction(Action.PAN).build()
        return NavigationTemplate.Builder().setActionStrip(strip).setMapActionStrip(mapStrip).build()
    }
}

/**
 * Search with the car's keyboard or voice: what you type goes to Waze / Google Maps, which find it and start the route.
 * With [saveAs] set, the address is kept as your Casa or Trabalho (and the route starts).
 */
class SearchScreen(carContext: CarContext, private val saveAs: Pair<String, String>?) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val hint = if (saveAs != null) "Endereço de ${saveAs.second}" else "Para onde?"
        return SearchTemplate.Builder(object : SearchTemplate.SearchCallback {
            override fun onSearchTextChanged(searchText: String) {}
            override fun onSearchSubmitted(searchText: String) {
                val q = searchText.trim()
                if (q.isEmpty()) return
                screenManager.pop()
                if (saveAs != null) {
                    // kept with its exact spot when Android's address search finds it
                    val car = carContext
                    Thread {
                        val hit = com.bordocar.Places.search(car, q, Drive.pos).firstOrNull()
                        val p = com.bordocar.Place(saveAs.second, hit?.address ?: q, hit?.lat, hit?.lon)
                        com.bordocar.Places.setSlot(car, saveAs.first, p)
                        android.os.Handler(android.os.Looper.getMainLooper()).post { navigateTo(car, p.target) }
                    }.apply { isDaemon = true }.start()
                } else navigateTo(carContext, q)
            }
        }).setHeaderAction(Action.BACK).setSearchHint(hint).setShowKeyboardByDefault(true)
            .setItemList(ItemList.Builder().setNoItemsMessage(if (saveAs != null) "Digite o endereço e confirme: ele fica salvo" else "Digite um lugar ou endereço: abre no Waze ou no Google Maps").build())
            .build()
    }
}

/** The car's own settings: Casa and Trabalho (change them here or on the phone). */
class SettingsScreen(carContext: CarContext) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()
        list.addItem(Row.Builder().setTitle("Casa e Trabalho").addText(listOf("casa", "trabalho").count { com.bordocar.Places.slot(carContext, it) != null }.let { if (it == 2) "Definidos" else "Toque para definir" })
            .setBrowsable(true).setOnClickListener { screenManager.push(PlacesScreen(carContext)) }.build())
        com.bordocar.ui.Modes.load(carContext)
        list.addItem(Row.Builder().setTitle("Modo do painel").addText(com.bordocar.ui.Modes.name() + " · toque para trocar")
            .setOnClickListener { com.bordocar.ui.Modes.next(carContext); invalidate() }.build())
        com.bordocar.ui.Sport.load(carContext)
        list.addItem(Row.Builder().setTitle("Esportivo acima de ${com.bordocar.ui.Sport.ON_KMH} km/h")
            .addText(if (com.bordocar.ui.Sport.enabled) "Ligado" else "Desligado")
            .setToggle(androidx.car.app.model.Toggle.Builder { on ->
                com.bordocar.ui.Sport.set(carContext, on); invalidate()
            }.setChecked(com.bordocar.ui.Sport.enabled).build()).build())
        list.addItem(Row.Builder().setTitle("Ver prévias").addText("Painel esportivo, mapa da curva, aviso").setBrowsable(true)
            .setOnClickListener { screenManager.push(PreviewsScreen(carContext)) }.build())
        val nav = Prefs(carContext).s("navapp", "waze")
        list.addItem(Row.Builder().setTitle("Navegar com").addText((if (nav == "maps") "Google Maps" else "Waze") + " · toque para trocar")
            .setOnClickListener { Prefs(carContext).put("navapp", if (nav == "maps") "waze" else "maps"); invalidate() }.build())
        return ListTemplate.Builder().setTitle("Bordo Car").setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }
}

/** The previews: the sporty dashboard, the map of the turn (Estrada), a notice over the map. */
class PreviewsScreen(carContext: CarContext) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()
        list.addItem(Row.Builder().setTitle("Painel esportivo").addText("Mostra por 14 segundos")
            .setOnClickListener { com.bordocar.ui.Sport.preview(carContext); screenManager.popToRoot() }.build())
        list.addItem(Row.Builder().setTitle("Mapa da curva (modo Estrada)").addText("Anda por uma rota perto de você até a primeira curva, por 16 segundos")
            .setOnClickListener { com.bordocar.ui.JunctionPreview.start(carContext); screenManager.popToRoot() }.build())
        list.addItem(Row.Builder().setTitle("Aviso por cima do mapa").addText("Toque e abra o Maps ou o Waze: aparece em 10 segundos")
            .setOnClickListener { com.bordocar.Notices.test(carContext); screenManager.popToRoot() }.build())
        return ListTemplate.Builder().setTitle("Ver prévias").setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }
}

/** Casa and Trabalho, set from the car. */
class PlacesScreen(carContext: CarContext) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()
        for ((key, label) in listOf("casa" to "Casa", "trabalho" to "Trabalho")) {
            val v = com.bordocar.Places.slot(carContext, key)?.address.orEmpty()
            list.addItem(Row.Builder().setTitle(label).addText(v.ifBlank { "Toque para definir" }).setBrowsable(true)
                .setOnClickListener { screenManager.push(SearchScreen(carContext, key to label)) }.build())
        }
        return ListTemplate.Builder().setTitle("Casa e Trabalho").setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }
}

/** Your favourite places (added on the phone): tap one and Waze / Google Maps take you there. */
class FavouritesScreen(carContext: CarContext) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val list = ItemList.Builder().setNoItemsMessage("Nenhum favorito ainda. Adicione no Bordo Car do celular, em Locais.")
        for (f in com.bordocar.Places.favourites(carContext).take(12)) {
            val r = Row.Builder().setTitle(f.name)
            if (f.address != f.name) r.addText(f.address)
            r.setOnClickListener { screenManager.pop(); navigateTo(carContext, f.target) }
            list.addItem(r.build())
        }
        return ListTemplate.Builder().setTitle("Favoritos").setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }
}

/**
 * Puts the dashboard on the car screen: Android Auto hands over a surface; a virtual display shows on it, and the dashboard
 * (Compose) runs on that display. Taps come in as positions and go to whatever card is there.
 *
 * When Android refuses the display's window, or nothing gets drawn, it's tried again (see [open]) instead of leaving the screen
 * black, and each step is noted in "Diagnóstico" ([CarLog]).
 */
class DashSurface(private val carContext: CarContext, private val actions: DashActions) : SurfaceCallback {
    private var surface: Surface? = null
    private var display: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private val owner = ComposeOwner()
    private val area = mutableStateOf<Rect?>(null)
    private val scale = mutableStateOf(1.5f)
    private var width = 1; private var height = 1; private var dpi = 160
    private var dens = 1f
    private var tries = 0
    private var drawn = false
    private var released = false
    private val ui = Handler(Looper.getMainLooper())
    private val reopen = Runnable { open() }
    // opened but nothing drawn: opened again once only (it may just be slow, and closing it over and over would make it worse)
    private var redone = false
    private val checkDrawn = Runnable {
        if (!drawn && surface != null) {
            if (redone) note("o painel continua sem desenhar")
            else { redone = true; failed("o painel abriu, mas nada foi desenhado") }
        }
    }

    private fun note(what: String) = CarLog.add(carContext, what)

    /** Sized to about 720 units across the screen's short side (the size the design is drawn for), never below the car's own scale. */
    private fun fit() {
        val short = minOf(width, height).toFloat()
        val perUnit = (short / 720f).coerceIn(dens * 0.95f, dens * 2.4f)
        scale.value = perUnit / dens
    }

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        val s = surfaceContainer.surface
        if (s == null || !s.isValid) { note("o Android Auto não entregou a tela"); return }
        val sameDpi = dpi == surfaceContainer.dpi
        surface = s; showing = true
        width = surfaceContainer.width.coerceAtLeast(1); height = surfaceContainer.height.coerceAtLeast(1); dpi = surfaceContainer.dpi.coerceAtLeast(1)
        note("tela recebida: ${width}×$height, $dpi dpi")
        val vd = display
        if (vd != null && sameDpi && presentation?.isShowing == true) {
            try { vd.surface = s; vd.resize(width, height, dpi); fit(); ui.removeCallbacks(checkDrawn); if (!drawn) ui.postDelayed(checkDrawn, DRAW_WAIT); return } catch (e: Exception) { note("a tela não foi reaproveitada: " + CarLog.brief(e)) }
        }
        tries = 0; redone = false
        open()
    }

    /**
     * Opens the dashboard on the surface. The display is private (only Bordo Car can draw on it); as some versions of Android refuse
     * a window on a private display while the app isn't open on the phone, every other try uses a public presentation display.
     */
    private fun open() {
        val s = surface ?: return
        close()
        val shared = tries % 2 == 1
        val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            (if (shared) DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION else 0)
        try {
            val vd = carContext.getSystemService(DisplayManager::class.java).createVirtualDisplay("BordoCar", width, height, dpi, s, flags)
                ?: throw IllegalStateException("sem tela virtual")
            display = vd
            val p = Presentation(carContext, vd.display)
            presentation = p
            dens = p.context.resources.displayMetrics.density
            fit()
            p.setContentView(content(p))
            // closed by Android (some versions do it when the screen changes size): opened again
            p.setOnDismissListener { if (presentation === p && !released) failed("o Android fechou o painel") }
            p.show()
            ui.postDelayed(checkDrawn, DRAW_WAIT)
        } catch (e: Exception) { failed("o painel não abriu" + (if (shared) " (tela pública)" else "") + ": " + CarLog.brief(e)) }
    }

    private fun content(p: Presentation): FrameLayout {
        val root = FrameLayout(p.context)
        owner.start()
        root.setViewTreeLifecycleOwner(owner); root.setViewTreeSavedStateRegistryOwner(owner); root.setViewTreeViewModelStoreOwner(owner)
        val view = ComposeView(p.context)
        val appCtx = carContext.applicationContext
        view.setContent {
            val base = LocalDensity.current
            val d = Density(base.density * scale.value, 1f)
            CompositionLocalProvider(LocalDensity provides d) {
                // keep inside the part Android Auto leaves free (its bar and buttons)
                val a = area.value
                fun px(v: Int) = (v.coerceAtLeast(0) / d.density).dp
                val l = px(a?.left ?: 0)
                val r = px(width - (a?.right ?: width)); val b = px(height - (a?.bottom ?: height))
                // (the top: Android Auto counts its two buttons there as covered, but the dashboard's top bar is made to sit under them)
                CompositionLocalProvider(com.bordocar.ui.LocalOnCar provides true) { Dashboard(appCtx, actions, l + 16.dp, 12.dp, r + 16.dp, b + 12.dp) }
                // (runs each time it's drawn; only the first one counts)
                Canvas(Modifier.size(1.dp)) {
                    if (!drawn && presentation === p) { drawn = true; ui.removeCallbacks(checkDrawn); ui.post { note("painel na tela") } }
                }
            }
        }
        root.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        return root
    }

    /** Notes why and tries again a little later; after the last try the reason goes on the car screen itself. */
    private fun failed(why: String) {
        note(why)
        close()
        val s = surface ?: return
        if (tries < WAITS.size) { ui.postDelayed(reopen, WAITS[tries]); tries++ }
        else showError(s, why)
    }

    /** (Only after the last try: once drawn on like this, the surface can't take the dashboard any more.) */
    private fun showError(s: Surface, why: String) {
        try {
            val c = s.lockCanvas(null)
            val size = minOf(width, height) / 24f
            val paint = android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE; textSize = size }
            val text = "O painel do Bordo Car não abriu.\n$why\n\nDesconecte e conecte o celular. Se continuar, veja o Diagnóstico no Bordo Car do celular."
            val w = (width * 0.7f).toInt().coerceAtLeast(1)
            c.drawColor(android.graphics.Color.BLACK)
            c.translate((width - w) / 2f, height * 0.25f)
            android.text.StaticLayout.Builder.obtain(text, 0, text.length, paint, w).build().draw(c)
            s.unlockCanvasAndPost(c)
        } catch (e: Exception) { note("nem o aviso apareceu na tela: " + CarLog.brief(e)) }
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        ui.removeCallbacks(reopen); ui.removeCallbacks(checkDrawn)
        surface = null; showing = false
        try { display?.surface = null } catch (e: Exception) { }
    }
    override fun onVisibleAreaChanged(visibleArea: Rect) {
        // an empty (or tiny) free area would push the whole dashboard off the screen: the whole screen is used then
        val ok = visibleArea.width() >= width * 0.3f && visibleArea.height() >= height * 0.3f
        if (!ok) note("área livre estranha, ignorada: ${visibleArea.toShortString()}")
        area.value = if (ok) Rect(visibleArea) else null
    }
    override fun onStableAreaChanged(stableArea: Rect) {}
    override fun onClick(x: Float, y: Float) {
        try { lastTap = "%.0f, %.0f".format(java.util.Locale.US, x, y) + if (CarTaps.hit(x, y)) " (botão)" else " (fora dos botões)" } catch (e: Exception) { }
    }
    companion object {
        @Volatile var lastTap = ""
        /** True while the dashboard has the car screen (not when Maps, Waze or the music does). */
        @Volatile var showing = false
        /** How long the first drawing may take (ms). */
        private const val DRAW_WAIT = 8_000L
        /** How long to wait before each new try (ms). */
        private val WAITS = longArrayOf(300L, 1_000L, 3_000L, 6_000L, 10_000L)
    }

    /** Takes the dashboard off the display (to open it again, or for good). */
    private fun close() {
        ui.removeCallbacks(reopen); ui.removeCallbacks(checkDrawn)
        val p = presentation; val d = display
        presentation = null; display = null; drawn = false
        try { p?.dismiss() } catch (e: Exception) { }
        try { d?.release() } catch (e: Exception) { }
    }

    fun release() {
        released = true
        surface = null; showing = false
        try { owner.stop() } catch (e: Exception) { }
        close()
    }
}

/** Lifecycle and saved state for Compose on the car screen (there's no activity there). */
class ComposeOwner : androidx.lifecycle.LifecycleOwner, androidx.savedstate.SavedStateRegistryOwner, androidx.lifecycle.ViewModelStoreOwner {
    private val reg = androidx.lifecycle.LifecycleRegistry(this)
    private val saved = androidx.savedstate.SavedStateRegistryController.create(this)
    private val store = androidx.lifecycle.ViewModelStore()
    override val lifecycle: androidx.lifecycle.Lifecycle get() = reg
    override val savedStateRegistry: androidx.savedstate.SavedStateRegistry get() = saved.savedStateRegistry
    override val viewModelStore: androidx.lifecycle.ViewModelStore get() = store
    private var on = false
    fun start() { if (on) return; on = true; saved.performRestore(null); reg.currentState = androidx.lifecycle.Lifecycle.State.RESUMED }
    fun stop() { if (!on) return; reg.currentState = androidx.lifecycle.Lifecycle.State.DESTROYED; store.clear() }
}
