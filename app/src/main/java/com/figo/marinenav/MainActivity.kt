package com.figo.marinenav

import android.Manifest
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration as AndroidConfiguration
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Point
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.WindowManager
import android.graphics.Rect
import android.view.View
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.figo.marinenav.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.tileprovider.MapTileProviderArray
import org.osmdroid.tileprovider.modules.MBTilesFileArchive
import org.osmdroid.tileprovider.modules.MapTileFileArchiveProvider
import org.osmdroid.tileprovider.tilesource.XYTileSource
import org.osmdroid.tileprovider.util.SimpleRegisterReceiver
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polygon
import org.osmdroid.views.overlay.Polyline
import org.osmdroid.views.overlay.mylocation.GpsMyLocationProvider
import org.osmdroid.views.overlay.mylocation.MyLocationNewOverlay
import java.io.File
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs

    private var locationOverlay: MyLocationNewOverlay? = null
    private var gpsProvider: GpsMyLocationProvider? = null
    private var gatewayMarker: Marker? = null
    private var gatewaySpeedKn: Double? = null

    // Liaison unique avec la passerelle NMEA du bateau (position, pilote ST2000, données NMEA) et
    // panneau latéral (pilote + données NMEA) affiché à côté ou sous la carte, à la demande.
    private val vm: PilotViewModel by viewModels()
    private var panel: SidePanelController? = null
    private var lastMarkerLat = Double.NaN
    private var lastMarkerLon = Double.NaN
    private var lastMarkerCog: Int? = null
    private var lastGatewayError: String? = null
    private var lastMobSmsStatus: String? = null

    private var navigationActive = false
    // Vrai quand le mode navigation doit alimenter le pilote en phrases RMB : force la liaison
    // avec la passerelle, même si le panneau pilote est fermé.
    private var navDataNeeded = false
    private val navHandler = Handler(Looper.getMainLooper())

    /** Affiche le temps de chargement d'une carte : rafraîchit chaque seconde l'indicateur pendant l'ouverture des MBTiles. */
    private val chartLoadingHandler = Handler(Looper.getMainLooper())
    private val navRunnable = object : Runnable {
        override fun run() {
            if (navigationActive) {
                updateNavigationInfo()
                navHandler.postDelayed(this, NAV_INTERVAL_MS)
            }
        }
    }

    // Mode navigation : la carte suit le bateau et une flèche montre son cap en direct.
    private lateinit var headingOverlay: HeadingArrowOverlay

    // Cibles AIS reçues de la passerelle : triangles orientés sur la carte, fiche d'infos au tap.
    private lateinit var aisOverlay: AisTargetsOverlay

    /** Le suivi est suspendu jusqu'à cet instant (SystemClock.uptimeMillis) après un déplacement manuel de la carte. */
    private var followPausedUntil = 0L
    private var touchStartedOnMap = false
    private val followRunnable = object : Runnable {
        override fun run() {
            if (navigationActive) {
                updateNavOverlays()
                navHandler.postDelayed(this, FOLLOW_INTERVAL_MS)
            }
        }
    }

    // Disparition automatique de la barre et des boutons après quelques secondes d'inactivité.
    private var controlsVisible = true
    private var navMenuExpanded = false
    private val controlsHandler = Handler(Looper.getMainLooper())
    private val hideControlsRunnable = Runnable { hideControls() }

    private val waypoints = mutableListOf<GeoPoint>()
    private val waypointMarkers = mutableListOf<Marker>()
    private var routeLine: Polyline? = null
    private var draggingIndex: Int? = null

    // Alarme de mouillage : marqueur du point d'ancrage et cercle du rayon affichés sur la carte.
    private var anchorMarker: Marker? = null
    private var anchorCircle: Polygon? = null

    // MOB (Man Over Board) : marqueur de la position marquée + ligne vers le bateau.
    private var mobMarker: Marker? = null
    private var mobLine: Polyline? = null
    private var pendingAnchorRadius = 60f
    private var pendingAnchorGrace = 5
    // Vrai pendant qu'on déplace le point d'ancrage avec le doigt sur la carte.
    private var anchorDragging = false

    // Le service démarre et s'arrête de façon asynchrone : on rafraîchit le marqueur et le cercle
    // de mouillage périodiquement tant que la surveillance est active, et une dernière fois
    // après l'arrêt, pour que l'affichage suive l'état réel du service (companion object).
    private val anchorOverlayRunnable = object : Runnable {
        override fun run() {
            updateAnchorOverlay()
            if (AnchorWatchService.active) controlsHandler.postDelayed(this, 2000)
        }
    }

    // Couleur du bouton Position GPS : vert quand une position est reçue (fix récent du GPS du
    // téléphone ou position de la passerelle), rouge sinon. Vérification périodique légère
    // pendant que la carte est affichée.
    private val locateColorRunnable = object : Runnable {
        override fun run() {
            updateLocateButtonColor()
            controlsHandler.postDelayed(this, LOCATE_COLOR_INTERVAL_MS)
        }
    }

    // Plusieurs cartes MBTiles peuvent être chargées en même temps : la 1ère de la liste est
    // prioritaire pour chaque tuile, les suivantes ne comblent que les trous de couverture.
    private var currentChartFiles: List<File> = emptyList()
    private var currentChartInfos: List<MbtilesInfo> = emptyList()
    // 0 = inactif, 1 = en attente du point de départ, 2 = en attente du point d'arrivée,
    // 3 = en attente de la destination de « Aller vers » (départ = position du bateau)
    private var autoRouteStep = 0
    private var autoRouteStart: GeoPoint? = null

    // Index du waypoint en cours de déplacement par simple touche sur la carte (bouton « Déplacer »).

    // Repère temporaire posé par « Voir sur la carte » (menu Waypoints).
    private var previewMarker: Marker? = null
    // Prochain waypoint à atteindre pendant la navigation (pour ne compter que les étapes restantes).
    private var nextWaypointIndex = 0

    private val trackPointsList = mutableListOf<TrackPoint>()
    private var trackLine: Polyline? = null
    private var viewedTrackLine: Polyline? = null // trace sauvegardée affichée depuis le menu Traces
    private var isRecordingTrack = false
    private val trackHandler = Handler(Looper.getMainLooper())
    private val trackRunnable = object : Runnable {
        override fun run() {
            if (isRecordingTrack) {
                currentPosition()?.let { addTrackPoint(it) }
                trackHandler.postDelayed(this, TRACK_INTERVAL_MS)
            }
        }
    }

    // Point de départ par défaut quand aucun point GPS n'a encore été mémorisé : le port de Bastia.
    private val defaultCenter = GeoPoint(42.7028, 9.4374) // Bastia
    private val defaultZoom = 13.0

    private val requestLocationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) enableMyLocation() else
                Toast.makeText(this, getString(R.string.permission_needed), Toast.LENGTH_LONG).show()
        }

    // Autorisations pour l'alarme de mouillage : notifications (Android 13+) et SMS éventuels,
    // la position étant déjà demandée par la carte. On démarre dès que la position est accordée.
    private val anchorPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (it[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                it[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            ) {
                startAnchorWatch(pendingAnchorRadius, pendingAnchorGrace)
            } else {
                Toast.makeText(this, getString(R.string.permission_needed), Toast.LENGTH_LONG).show()
            }
        }

    // Autorisation SMS pour le SMS de détresse MOB : demandée au moment du déclenchement,
    // puis le MOB est déclenché dès que la permission est accordée.
    private val mobSmsPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                vm.triggerMob("MOB manuel")
                Toast.makeText(this, getString(R.string.mob_triggered), Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, getString(R.string.permission_needed), Toast.LENGTH_LONG).show()
            }
        }

    // Demande la permission SEND_SMS dès que l'option SMS de détresse est activée (au démarrage
    // et au retour des réglages) : un MOB auto ou montre ne peut pas la demander au moment du
    // déclenchement, le SMS serait alors muet.
    private val mobSmsPermissionOnStartup =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private fun ensureMobSmsPermission() {
        if (prefs.mobSmsEnabled &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            mobSmsPermissionOnStartup.launch(Manifest.permission.SEND_SMS)
        }
    }

    private val openSettings =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            AppCompatDelegate.setDefaultNightMode(prefs.themeMode.nightMode)
            vm.reloadSettings()
            vm.setGarminEnabled(prefs.garminEnabled)
            setupPositionSource()
            // Pas de recentrage sur le centre de la carte : au retour des réglages, la carte
            // garde sa position et son zoom actuels (comme au chargement initial).
            lifecycleScope.launch { loadCharts(ChartStore.list(this@MainActivity), centerOnChart = false) }
            panel?.onSettingsChanged()
            updateConnections()
            updateDepthOverlay(vm.ui.value)
            // La taille du bandeau navigation et des icônes de la carte peuvent avoir changé.
            applyNavBannerScale()
            applyIconScale()
            // L'option SMS de détresse MOB a peut-être été activée : demander la permission tout de suite.
            ensureMobSmsPermission()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        CrashReporter.install(applicationContext)
        // osmdroid a besoin d'une configuration (user-agent + dossier de cache) avant tout usage de MapView.
        Configuration.getInstance().load(
            applicationContext,
            getSharedPreferences("osmdroid_prefs", MODE_PRIVATE)
        )
        Configuration.getInstance().userAgentValue = packageName
        Configuration.getInstance().osmdroidBasePath = File(filesDir, "osmdroid")
        Configuration.getInstance().osmdroidTileCache = File(filesDir, "osmdroid/tiles")

        // Thème (Auto / Clair / Sombre) choisi dans les réglages, appliqué à toute l'appli.
        AppCompatDelegate.setDefaultNightMode(AppPrefs(this).themeMode.nightMode)
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CrashReporter.showLastCrashOnce(this)

        prefs = AppPrefs(this)

        binding.toolbar.inflateMenu(R.menu.main_menu)
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_settings -> {
                    openSettings.launch(Intent(this, SettingsActivity::class.java))
                    true
                }
                R.id.action_demo -> {
                    toggleDemo()
                    item.setTitle(if (vm.demoActive) R.string.menu_demo_stop else R.string.menu_demo)
                    true
                }
                R.id.action_pilot -> {
                    panel?.togglePilot()
                    true
                }
                R.id.action_nmea -> {
                    panel?.toggleNmea()
                    true
                }
                R.id.action_clear_route -> {
                    removeLastWaypoint()
                    true
                }
                R.id.action_load_route -> {
                    promptLoadRoute()
                    true
                }
                R.id.action_auto_route -> {
                    startAutoRoutePicker()
                    true
                }
                R.id.action_goto -> {
                    startGoToPicker()
                    true
                }
                R.id.action_anchor -> {
                    showAnchorDialog()
                    true
                }
                R.id.action_waypoints -> {
                    showSavedWaypoints()
                    true
                }
                R.id.action_tracks -> {
                    showSavedTracks()
                    true
                }
                else -> false
            }
        }

        binding.mapView.setMultiTouchControls(true)
        // Le contrôle de zoom intégré d'osmdroid est désactivé : le zoom se fait au geste (pinch),
        // il n'y a plus de boutons + / - à l'écran.
        binding.mapView.setBuiltInZoomControls(false)
        // Au démarrage, la carte se cale sur le dernier point GPS connu de la session
        // précédente, avec son dernier niveau de zoom ; sinon sur Bastia par défaut.
        val lastLat = prefs.lastKnownLatitude
        val lastLon = prefs.lastKnownLongitude
        if (!lastLat.isNaN() && !lastLon.isNaN()) {
            binding.mapView.controller.setZoom(prefs.lastKnownZoom.takeIf { it > 0.0 } ?: defaultZoom)
            binding.mapView.controller.setCenter(GeoPoint(lastLat, lastLon))
        } else {
            binding.mapView.controller.setZoom(defaultZoom)
            binding.mapView.controller.setCenter(defaultCenter)
        }
        headingOverlay = HeadingArrowOverlay(resources.displayMetrics.density)
        binding.mapView.overlays.add(headingOverlay)
        aisOverlay = AisTargetsOverlay(resources.displayMetrics.density)
        aisOverlay.iconScale = iconScaleFactor()
        binding.mapView.overlays.add(aisOverlay)
        // Pas de source en ligne par défaut : tant qu'aucun MBTiles n'est chargé, la carte reste vide (grise).
        binding.mapView.setUseDataConnection(false)

        // Appui long sur la carte : sur un waypoint existant = le glisser ; sinon = en créer un nouveau.
        val mapEvents = MapEventsOverlay(object : MapEventsReceiver {
            override fun singleTapConfirmedHelper(p: GeoPoint?): Boolean {
                val point = p ?: return false
                // Sélection d'un waypoint existant : même zone de tolérance généreuse que pour
                // démarrer un glisser (voir findNearbyWaypointIndex), plutôt que la détection
                // native d'osmdroid qui ne réagit que sur les pixels exacts de l'icône. On ne le
                // fait que hors sélection d'un point de route auto/aller à, pour ne pas gêner ce choix.
                if (autoRouteStep == 0) {
                    // Tap sur une cible AIS : affiche sa fiche d'informations.
                    val touchPx = Point()
                    binding.mapView.projection.toPixels(point, touchPx)
                    val aisHit = aisOverlay.hitTest(touchPx, binding.mapView, 56f * resources.displayMetrics.density * iconScaleFactor())
                    if (aisHit != null) {
                        showAisTargetDialog(aisHit)
                        return true
                    }
                    val hitIndex = findNearbyWaypointIndex(point)
                    if (hitIndex != null) {
                        waypointMarkers.getOrNull(hitIndex)?.let { showWaypointDialog(it) }
                        return true
                    }
                    // Tap sur le tracé de la route (hors d'un waypoint précis) : propose de
                    // l'enregistrer, à la place de l'ancienne entrée du menu ⋮.
                    if (isNearRouteLine(point)) {
                        promptSaveRoute()
                        return true
                    }
                }
                return when (autoRouteStep) {
                    1 -> {
                        autoRouteStart = point
                        autoRouteStep = 2
                        Toast.makeText(this@MainActivity, getString(R.string.auto_route_tap_end), Toast.LENGTH_SHORT).show()
                        true
                    }
                    2 -> {
                        autoRouteStep = 0
                        val start = autoRouteStart
                        autoRouteStart = null
                        if (start != null) runAutoRoute(start, point)
                        true
                    }
                    3 -> {
                        autoRouteStep = 0
                        goTo(point)
                        true
                    }
                    else -> false
                }
            }
            override fun longPressHelper(p: GeoPoint?): Boolean {
                val point = p ?: return false
                val hitIndex = findNearbyWaypointIndex(point)
                if (hitIndex != null) {
                    draggingIndex = hitIndex
                    Toast.makeText(this@MainActivity, getString(R.string.waypoint_drag_hint), Toast.LENGTH_SHORT).show()
                } else if (AnchorWatchService.active && isNearAnchor(point)) {
                    // Appui long sur le marqueur d'ancrage : on déplace le cercle de surveillance.
                    anchorDragging = true
                    Toast.makeText(this@MainActivity, getString(R.string.anchor_drag_hint), Toast.LENGTH_SHORT).show()
                } else {
                    addWaypoint(point)
                }
                return true
            }
        })
        binding.mapView.overlays.add(0, mapEvents)

        // Tant qu'on déplace un waypoint (voir ci-dessus), on intercepte nous-mêmes le glissé du
        // doigt pour repositionner le marqueur, au lieu de laisser la carte se déplacer.
        binding.mapView.setOnTouchListener { _, event ->
            val idx = draggingIndex
            if (idx == null && !anchorDragging) {
                false
            } else {
                when (event.action) {
                    MotionEvent.ACTION_MOVE -> {
                        val raw = binding.mapView.projection.fromPixels(
                            event.x.toInt(), event.y.toInt()
                        )
                        val geoPoint = GeoPoint(raw.latitude, raw.longitude)
                        if (idx != null) {
                            waypoints[idx] = geoPoint
                            waypointMarkers.getOrNull(idx)?.position = geoPoint
                            routeLine?.setPoints(waypoints)
                        } else {
                            // Déplacement du point d'ancrage de l'alarme de mouillage.
                            AnchorWatchService.relocateAnchor(geoPoint.latitude, geoPoint.longitude)
                            updateAnchorOverlay()
                        }
                        binding.mapView.invalidate()
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (idx != null) {
                            draggingIndex = null
                            refreshWaypointSnippets()
                            updateInfoPill()
                        } else {
                            anchorDragging = false
                            Toast.makeText(this, getString(R.string.anchor_moved), Toast.LENGTH_SHORT).show()
                        }
                        binding.mapView.invalidate()
                        true
                    }
                    else -> true
                }
            }
        }

        binding.fabNavigation.setOnClickListener { setNavMenuExpanded(!navMenuExpanded) }

        binding.fabNavMode.setOnClickListener {
            toggleNavigationMode()
            setNavMenuExpanded(false)
        }

        // Position GPS : bouton toujours visible en bas à gauche (ex-menu Navigation).
        binding.fabLocate.setOnClickListener {
            val here = currentPosition()
            if (here != null) {
                followPausedUntil = 0L
                binding.mapView.controller.animateTo(here)
            } else {
                Toast.makeText(this, getString(R.string.permission_needed), Toast.LENGTH_SHORT).show()
            }
        }

        binding.fabTrackToggle.setOnClickListener {
            toggleTrackRecording()
            setNavMenuExpanded(false)
        }

        // Bouton d'urgence MOB : appui court = déclencher un MOB à la position actuelle ;
        // appui long = annuler le MOB en cours.
        binding.fabMob.setOnClickListener {
            if (vm.mob.value != null) {
                vm.clearMob()
                Toast.makeText(this, getString(R.string.mob_cleared), Toast.LENGTH_SHORT).show()
            } else {
                if (currentPosition() == null) {
                    Toast.makeText(this, getString(R.string.mob_no_position), Toast.LENGTH_LONG).show()
                } else if (prefs.mobSmsEnabled &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    mobSmsPermission.launch(Manifest.permission.SEND_SMS)
                } else {
                    vm.triggerMob("MOB manuel")
                    Toast.makeText(this, getString(R.string.mob_triggered), Toast.LENGTH_LONG).show()
                }
            }
        }
        binding.fabMob.setOnLongClickListener {
            if (vm.mob.value != null) {
                vm.clearMob()
                Toast.makeText(this, getString(R.string.mob_cleared), Toast.LENGTH_SHORT).show()
                true
            } else false
        }

        // Recharge automatiquement les cartes déjà chargées lors d'une session précédente.
        // Sans recentrage sur le centre de la carte : au démarrage, l'affichage reste sur le
        // dernier point GPS connu, ou sur Bastia par défaut.
        lifecycleScope.launch { loadCharts(ChartStore.list(this@MainActivity), centerOnChart = false) }

        panel = SidePanelController(
            activity = this,
            binding = binding,
            vm = vm,
            prefs = prefs,
            onOpenSettings = { openSettings.launch(Intent(this, SettingsActivity::class.java)) },
            onSectionsChanged = { updateConnections() },
        )

        // Position, route et vitesse issues de la passerelle : alimentent le bateau sur la carte.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.ui.collect {
                    onNmeaState(it)
                    onAisTargets(it.aisTargets)
                    updateDepthOverlay(it)
                    updateMobOverlay(it.mob)
                    if (it.mobSms.isNotEmpty() && it.mobSms != lastMobSmsStatus) {
                        lastMobSmsStatus = it.mobSms
                        Toast.makeText(this@MainActivity, it.mobSms, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        binding.demoBadge.visibility = if (vm.demoActive) View.VISIBLE else View.GONE
        if (vm.demoActive) {
            binding.toolbar.menu.findItem(R.id.action_demo)?.setTitle(R.string.menu_demo_stop)
        }
        setupPositionSource()
        updateConnections()
        showControls()
        ensureMobSmsPermission()
        applyIconScale()
        // Le MOB a besoin de la position courante de la carte même quand aucun volet
        // pilote/NMEA n'est ouvert : on la fournit ici (GPS téléphone ou passerelle).
        vm.setPositionProvider {
            currentPosition()?.let { it.latitude to it.longitude }
        }
    }

    // ----- Alarme de mouillage : le GPS du téléphone surveille la position du bateau. -----

    /** Ouvre le dialogue de l'alarme : démarrage avec choix du rayon, ou arrêt si elle est active. */
    private fun showAnchorDialog() {
        if (AnchorWatchService.active) {
            AlertDialog.Builder(this)
                .setTitle(R.string.anchor_watch_title)
                .setMessage(
                    AnchorWatchService.statusText
                        ?: getString(R.string.anchor_started, AnchorWatchService.anchorRadius.toInt())
                )
                .setPositiveButton(R.string.anchor_stop) { _, _ -> stopAnchorWatch() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        val dialogView = layoutInflater.inflate(R.layout.dialog_anchor, null)
        val radios = dialogView.findViewById<RadioGroup>(R.id.radioAnchorRadius)
        val radiosGrace = dialogView.findViewById<RadioGroup>(R.id.radioAnchorGrace)
        // Les derniers choix (rayon + grâce) sont mémorisés entre deux activations.
        when (prefs.anchorLastRadius) {
            30 -> radios.check(R.id.radioAnchor30)
            100 -> radios.check(R.id.radioAnchor100)
            else -> radios.check(R.id.radioAnchor60)
        }
        when (prefs.anchorLastGrace) {
            0 -> radiosGrace.check(R.id.radioGrace0)
            15 -> radiosGrace.check(R.id.radioGrace15)
            30 -> radiosGrace.check(R.id.radioGrace30)
            else -> radiosGrace.check(R.id.radioGrace5)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.anchor_watch_title)
            .setView(dialogView)
            .setPositiveButton(R.string.anchor_start) { _, _ ->
                pendingAnchorRadius = when (radios.checkedRadioButtonId) {
                    R.id.radioAnchor30 -> 30f
                    R.id.radioAnchor100 -> 100f
                    else -> 60f
                }
                pendingAnchorGrace = when (radiosGrace.checkedRadioButtonId) {
                    R.id.radioGrace0 -> 0
                    R.id.radioGrace15 -> 15
                    R.id.radioGrace30 -> 30
                    else -> 5
                }
                prefs.anchorLastRadius = pendingAnchorRadius.toInt()
                prefs.anchorLastGrace = pendingAnchorGrace
                startAnchorWatchWithPermissions(pendingAnchorRadius, pendingAnchorGrace)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Demande les autorisations utiles (position, notifications, SMS) avant de démarrer. */
    private fun startAnchorWatchWithPermissions(radius: Float, graceMin: Int) {
        pendingAnchorRadius = radius
        pendingAnchorGrace = graceMin
        val wanted = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            wanted.add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        if (prefs.anchorSmsEnabled && prefs.anchorSmsNumber.isNotBlank() &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED
        ) wanted.add(Manifest.permission.SEND_SMS)
        if (wanted.isEmpty()) startAnchorWatch(radius, graceMin)
        else anchorPermissions.launch(wanted.toTypedArray())
    }

    /** Démarre la surveillance : le point d'ancrage est la dernière position GPS connue du téléphone. */
    private fun startAnchorWatch(radius: Float, graceMin: Int) {
        var lat = Double.NaN
        var lon = Double.NaN
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            try {
                val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
                val last = listOf(
                    LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER,
                    LocationManager.PASSIVE_PROVIDER
                ).mapNotNull { lm.getLastKnownLocation(it) }
                    .maxByOrNull { it.time }
                if (last != null && System.currentTimeMillis() - last.time < 15 * 60 * 1000L) {
                    lat = last.latitude
                    lon = last.longitude
                }
            } catch (_: SecurityException) { }
        }
        ContextCompat.startForegroundService(
            this,
            Intent(this, AnchorWatchService::class.java)
                .putExtra(AnchorWatchService.EXTRA_LAT, lat)
                .putExtra(AnchorWatchService.EXTRA_LON, lon)
                .putExtra(AnchorWatchService.EXTRA_RADIUS, radius)
                .putExtra(AnchorWatchService.EXTRA_GRACE_MIN, graceMin)
        )
        Toast.makeText(this, getString(R.string.anchor_started, radius.toInt()), Toast.LENGTH_LONG).show()
        updateAnchorOverlay()
        // Le service publie son état (point d'ancrage, rayon) de façon asynchrone : on rafraîchit
        // la carte périodiquement jusqu'à l'arrêt de la surveillance.
        controlsHandler.removeCallbacks(anchorOverlayRunnable)
        controlsHandler.postDelayed(anchorOverlayRunnable, 300)
    }

    /** Arrête la surveillance de mouillage. */
    private fun stopAnchorWatch() {
        stopService(Intent(this, AnchorWatchService::class.java))
        updateAnchorOverlay()
        // L'arrêt du service est asynchrone : ce rafraîchissement différé retire le marqueur et
        // le cercle dès que la surveillance est réellement inactive.
        controlsHandler.removeCallbacks(anchorOverlayRunnable)
        controlsHandler.postDelayed(anchorOverlayRunnable, 300)
    }

    /** Le point touché est-il sur (ou juste à côté de) le marqueur du point d'ancrage ? */
    private fun isNearAnchor(point: GeoPoint): Boolean {
        if (!AnchorWatchService.anchorSet) return false
        val projection = binding.mapView.projection
        val pAnchor = projection.toPixels(GeoPoint(AnchorWatchService.anchorLat, AnchorWatchService.anchorLon), null)
        val pTouch = projection.toPixels(point, null)
        if (pAnchor == null || pTouch == null) return false
        val tolerance = 36 * resources.displayMetrics.density
        val dx = pAnchor.x - pTouch.x
        val dy = pAnchor.y - pTouch.y
        return dx * dx + dy * dy <= tolerance * tolerance
    }

    /** Affiche (ou retire) le marqueur du point d'ancrage et le cercle du rayon sur la carte. */
    private fun updateAnchorOverlay() {
        if (AnchorWatchService.active && AnchorWatchService.anchorSet) {
            if (anchorCircle == null) {
                val circle = Polygon().apply {
                    outlinePaint.color = Color.rgb(240, 169, 59)
                    outlinePaint.strokeWidth = 3f
                    fillPaint.color = Color.argb(30, 240, 169, 59)
                }
                anchorCircle = circle
                binding.mapView.overlays.add(circle)
                val marker = Marker(binding.mapView)
                marker.icon = scaledIconDrawable(R.drawable.ic_anchor)
                marker.relatedObject = R.drawable.ic_anchor
                marker.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                anchorMarker = marker
                binding.mapView.overlays.add(marker)
            }
            val center = GeoPoint(AnchorWatchService.anchorLat, AnchorWatchService.anchorLon)
            anchorCircle?.points = Polygon.pointsAsCircle(center, AnchorWatchService.anchorRadius.toDouble())
            anchorMarker?.position = center
            anchorMarker?.title = getString(R.string.anchor_watch_title)
            anchorMarker?.snippet =
                getString(R.string.anchor_marker_snippet, AnchorWatchService.anchorRadius.toInt())
        } else {
            anchorCircle?.let { binding.mapView.overlays.remove(it) }
            anchorMarker?.let { binding.mapView.overlays.remove(it) }
            anchorCircle = null
            anchorMarker = null
        }
        binding.mapView.invalidate()
    }

    /**
     * Affiche (ou retire) le MOB sur la carte : marqueur rouge à la position marquée, ligne
     * pointillée vers le bateau, et pastille d'info (distance + relèvement) en haut de l'écran.
     */
    private fun updateMobOverlay(mob: MobEvent?) {
        if (mob == null) {
            mobMarker?.let { binding.mapView.overlays.remove(it) }
            mobLine?.let { binding.mapView.overlays.remove(it) }
            mobMarker = null
            mobLine = null
            binding.mobInfoText.visibility = View.GONE
            binding.mapView.invalidate()
            return
        }
        val mobPoint = GeoPoint(mob.latitude, mob.longitude)
        if (mobMarker == null) {
            val marker = Marker(binding.mapView)
            marker.icon = scaledIconDrawable(R.drawable.ic_mob)
            marker.relatedObject = R.drawable.ic_mob
            marker.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
            mobMarker = marker
            binding.mapView.overlays.add(marker)
            val line = Polyline(binding.mapView).apply {
                outlinePaint.color = Color.rgb(217, 35, 35)
                outlinePaint.strokeWidth = 5f
                outlinePaint.pathEffect = android.graphics.DashPathEffect(floatArrayOf(18f, 12f), 0f)
            }
            mobLine = line
            binding.mapView.overlays.add(line)
        }
        mobMarker?.position = mobPoint
        mobMarker?.title = getString(R.string.mob_marker_title)
        mobMarker?.snippet = mob.reason
        val here = currentPosition()
        if (here != null) {
            mobLine?.setPoints(listOf(here, mobPoint))
            val distM = here.distanceToAsDouble(mobPoint)
            val bearing = bearingDeg(here.latitude, here.longitude, mobPoint.latitude, mobPoint.longitude)
            val distText = if (distM < 1000) {
                getString(R.string.mob_info_dist_m_fmt, distM.toInt())
            } else {
                getString(R.string.mob_info_dist_nm_fmt, distM / 1852.0)
            }
            binding.mobInfoText.text = getString(R.string.mob_info_fmt, distText, bearing)
            binding.mobInfoText.visibility = View.VISIBLE
        } else {
            mobLine?.setPoints(listOf(mobPoint))
            binding.mobInfoText.visibility = View.GONE
        }
        binding.mapView.invalidate()
    }

    /** Relèvement initial (degrés, 0 = nord) du point (lat1, lon1) vers le point (lat2, lon2). */
    private fun bearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Int {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLambda = Math.toRadians(lon2 - lon1)
        val y = Math.sin(dLambda) * Math.cos(phi2)
        val x = Math.cos(phi1) * Math.sin(phi2) -
            Math.sin(phi1) * Math.cos(phi2) * Math.cos(dLambda)
        return ((Math.toDegrees(Math.atan2(y, x)) % 360.0) + 360.0).toInt() % 360
    }

    /** La position du bateau vient de la passerelle (réglage) ou du bateau simulé (mode démo). */
    private fun gatewayPositionActive(): Boolean =
        prefs.source == AppPrefs.Source.GATEWAY || vm.demoActive

    /** Active ou coupe le mode démo ; le bateau simulé démarre au centre de la carte affichée. */
    private fun toggleDemo() {
        val center = binding.mapView.mapCenter
        val enable = !vm.demoActive
        vm.setDemo(enable, center.latitude, center.longitude)
        binding.demoBadge.visibility = if (enable) View.VISIBLE else View.GONE
        // Bascule la source de position de la carte (bateau simulé <-> vrai GPS) et la liaison.
        setupPositionSource()
        updateConnections()
        panel?.onSettingsChanged()
        val message = when {
            !enable -> R.string.demo_stopped
            prefs.garminEnabled -> R.string.demo_started_watch
            else -> R.string.demo_started
        }
        Toast.makeText(this, getString(message), Toast.LENGTH_LONG).show()
    }

    override fun onStart() {
        super.onStart()
        vm.setForeground(true)
    }

    override fun onStop() {
        super.onStop()
        vm.setForeground(false)
    }

    override fun onConfigurationChanged(newConfig: AndroidConfiguration) {
        super.onConfigurationChanged(newConfig)
        panel?.onConfigurationChanged()
    }

    /**
     * Ouvre ou coupe la liaison avec la passerelle selon ce qui en a besoin : la source de position
     * (passerelle), un panneau ouvert (pilote / données NMEA) ou la montre Garmin. Le GPS du
     * téléphone n'alimente les panneaux que si la source de position est le téléphone.
     */
    private fun updateConnections() {
        val gatewaySource = prefs.source == AppPrefs.Source.GATEWAY
        val pilotOpen = panel?.pilotOpen == true
        val panelsOpen = pilotOpen || panel?.nmeaOpen == true
        vm.configure(
            connectGateway = gatewaySource || panelsOpen || prefs.garminEnabled || navDataNeeded,
            phoneData = panelsOpen && !gatewayPositionActive(),
        )
        // L'écran reste allumé si l'option est cochée dans les réglages, ou tant que le pilote
        // est affiché (cockpit).
        if (pilotOpen || prefs.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /** Pastille de profondeur au-dessus du bouton GPS : visible si l'option est cochée et la mesure fraîche (< 30 s). */
    private fun updateDepthOverlay(ui: UiState) {
        val d = ui.depthM?.takeIf { System.currentTimeMillis() - ui.depthAt < 30_000 }
        if (prefs.showDepthOnMap && d != null) {
            binding.txtDepthOverlay.text = getString(R.string.depth_m_fmt, d)
            binding.txtDepthOverlay.visibility = View.VISIBLE
        } else {
            binding.txtDepthOverlay.visibility = View.GONE
        }
    }

    /** Met à jour le bateau sur la carte (source = passerelle) et prévient d'une erreur de connexion. */
    private fun onNmeaState(ui: UiState) {
        if (!gatewayPositionActive()) return
        val marker = gatewayMarker ?: return

        val err = ui.error
        if (ui.link == Link.CONNECTED) {
            lastGatewayError = null
        } else if (err != null && err != lastGatewayError) {
            lastGatewayError = err
            Toast.makeText(this, "Passerelle NMEA : $err", Toast.LENGTH_SHORT).show()
        }

        val g = ui.gps
        gatewaySpeedKn = if (g != null && g.fix && System.currentTimeMillis() - g.at < 10_000) g.sog else null
        val lat = g?.lat
        val lon = g?.lon
        if (g == null || lat == null || lon == null) return
        if (lat == lastMarkerLat && lon == lastMarkerLon && g.cog == lastMarkerCog) return
        lastMarkerLat = lat
        lastMarkerLon = lon
        lastMarkerCog = g.cog
        marker.position = GeoPoint(lat, lon)
        marker.isEnabled = true
        g.cog?.let { marker.rotation = it.toFloat() }
        binding.mapView.invalidate()
    }

    /** Recopie les cibles AIS reçues dans l'overlay de la carte (triangles orientés). */
    private fun onAisTargets(targets: Map<Int, AisTarget>) {
        aisOverlay.targets = targets
        binding.mapView.invalidate()
    }

    /** Fiche d'infos d'une cible AIS : nom, MMSI, position, route/vitesse, dimensions, destination... */
    private fun showAisTargetDialog(t: AisTarget) {
        val title = t.name ?: getString(R.string.ais_target_title, t.mmsi)
        val lines = mutableListOf<String>()
        lines.add(getString(R.string.ais_mmsi_fmt, t.mmsi))
        if (t.lat != null && t.lon != null) {
            lines.add(getString(R.string.ais_position_fmt, formatLatLon(t.lat, t.lon)))
        }
        t.callsign?.let { lines.add(getString(R.string.ais_callsign_fmt, it)) }
        t.shipType?.let { lines.add(getString(R.string.ais_ship_type_fmt, aisShipTypeLabel(it))) }
        val cog = t.cog
        val sog = t.sog
        if (cog != null || sog != null) {
            val cogTxt = cog?.let { "%.0f°".format(it) } ?: "--"
            val sogTxt = sog?.let { "%.1f nd".format(it) } ?: "--"
            lines.add(getString(R.string.ais_move_fmt, cogTxt, sogTxt))
        }
        if (t.heading != null) lines.add(getString(R.string.ais_heading_fmt, "%.0f°".format(t.heading)))
        t.status?.let { lines.add(getString(R.string.ais_status_fmt, aisStatusLabel(it))) }
        t.destination?.let { lines.add(getString(R.string.ais_destination_fmt, it)) }
        if (t.lengthM != null || t.beamM != null) {
            lines.add(getString(R.string.ais_size_fmt, t.lengthM ?: 0, t.beamM ?: 0))
        }
        t.draughtM?.let { lines.add(getString(R.string.ais_draught_fmt, "%.1f".format(it))) }
        if (t.positionAt > 0) {
            val ageS = ((System.currentTimeMillis() - t.positionAt) / 1000).toInt()
            lines.add(getString(R.string.ais_age_fmt, ageS))
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(lines.joinToString("\n"))
            .setNegativeButton(android.R.string.ok, null)
            .show()
    }

    /** Coordonnées en degrés décimaux lisibles (ex. 42.70° N, 9.44° E). */
    private fun formatLatLon(lat: Double, lon: Double): String {
        fun one(v: Double, pos: String, neg: String) =
            "%.4f°%s".format(kotlin.math.abs(v), if (v >= 0) pos else neg)
        return "${one(lat, "N", "S")}, ${one(lon, "E", "O")}"
    }

    private fun aisStatusLabel(status: Int): String = when (status) {
        0 -> getString(R.string.ais_status_0)
        1 -> getString(R.string.ais_status_1)
        2 -> getString(R.string.ais_status_2)
        3 -> getString(R.string.ais_status_3)
        4 -> getString(R.string.ais_status_4)
        5 -> getString(R.string.ais_status_5)
        6 -> getString(R.string.ais_status_6)
        7 -> getString(R.string.ais_status_7)
        8 -> getString(R.string.ais_status_8)
        else -> getString(R.string.ais_status_other)
    }

    private fun aisShipTypeLabel(type: Int): String = when (type) {
        in 20..29 -> getString(R.string.ais_ship_wig)
        30 -> getString(R.string.ais_ship_fishing)
        31, 32 -> getString(R.string.ais_ship_towing)
        33 -> getString(R.string.ais_ship_dredging)
        34 -> getString(R.string.ais_ship_diving)
        35 -> getString(R.string.ais_ship_military)
        36 -> getString(R.string.ais_ship_sailing)
        37 -> getString(R.string.ais_ship_pleasure)
        in 40..49 -> getString(R.string.ais_ship_hsc)
        in 50..59 -> getString(R.string.ais_ship_special)
        in 60..69 -> getString(R.string.ais_ship_passenger)
        in 70..79 -> getString(R.string.ais_ship_cargo)
        in 80..89 -> getString(R.string.ais_ship_tanker)
        else -> getString(R.string.ais_ship_other, type)
    }

    /** Tout appui sur l'écran réaffiche la barre/les boutons ; le 1er appui après une disparition
     *  ne fait que les réafficher (il n'est pas transmis en dessous), pour éviter un appui accidentel. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        // Pendant la navigation, faire glisser ou zoomer la carte suspend le suivi quelques secondes
        // (le temps de regarder ailleurs) ; il reprend seul, ou tout de suite avec « Position GPS ».
        if (navigationActive) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val r = Rect()
                    touchStartedOnMap = binding.mapContainer.getGlobalVisibleRect(r) &&
                        r.contains(ev.rawX.toInt(), ev.rawY.toInt())
                }
                MotionEvent.ACTION_MOVE ->
                    if (touchStartedOnMap) followPausedUntil = SystemClock.uptimeMillis() + FOLLOW_RESUME_MS
            }
        }
        // Un appui sur le panneau pilote / NMEA n'est jamais retenu : une commande (Standby !) ne doit
        // pas être perdue parce que la barre de la carte s'était masquée.
        if (ev.action == MotionEvent.ACTION_DOWN && binding.sidePanelContainer.visibility == View.VISIBLE) {
            val r = Rect()
            val x = ev.rawX.toInt()
            val y = ev.rawY.toInt()
            // Panneau ou poignée de séparation : l'appui passe toujours.
            if ((binding.sidePanelContainer.getGlobalVisibleRect(r) && r.contains(x, y)) ||
                (binding.splitHandle.getGlobalVisibleRect(r) && r.contains(x, y))
            ) {
                return super.dispatchTouchEvent(ev)
            }
        }
        if (ev.action == MotionEvent.ACTION_DOWN && !controlsVisible) {
            showControls()
            return true
        }
        if (ev.action == MotionEvent.ACTION_DOWN) {
            showControls()
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun showControls() {
        controlsVisible = true
        binding.toolbar.visibility = View.VISIBLE
        binding.fabNavigation.visibility = View.VISIBLE
        setNavMenuExpanded(navMenuExpanded)
        setNavInfoTopMargin(withToolbar = true)
        controlsHandler.removeCallbacks(hideControlsRunnable)
        controlsHandler.postDelayed(hideControlsRunnable, CONTROLS_HIDE_DELAY_MS)
    }

    private fun hideControls() {
        controlsVisible = false
        binding.toolbar.visibility = View.INVISIBLE
        binding.fabNavigation.visibility = View.INVISIBLE
        setNavMenuExpanded(false)
        setNavInfoTopMargin(withToolbar = false)
    }

    /** Déplie ou replie « Démarrer » et « Trace » au-dessus du bouton Navigation. */
    private fun setNavMenuExpanded(expanded: Boolean) {
        navMenuExpanded = expanded
        val visibility = if (expanded && controlsVisible) View.VISIBLE else View.GONE
        binding.fabNavMode.visibility = visibility
        binding.fabTrackToggle.visibility = visibility
    }

    /** Remonte le bandeau de navigation quand la barre d'outils est masquée (plein écran). */
    private fun setNavInfoTopMargin(withToolbar: Boolean) {
        val marginDp = if (withToolbar) NAV_MARGIN_WITH_TOOLBAR_DP else NAV_MARGIN_FULLSCREEN_DP
        val marginPx = (marginDp * resources.displayMetrics.density).toInt()
        val params = binding.navInfoText.layoutParams as ConstraintLayout.LayoutParams
        params.topMargin = marginPx
        binding.navInfoText.layoutParams = params
    }

    /** Position actuelle, peu importe la source configurée (GPS interne ou passerelle). */
    private fun currentPosition(): GeoPoint? =
        locationOverlay?.myLocation ?: gatewayMarker?.takeIf { it.isEnabled }?.position

    /**
     * Une position est « active » si le GPS du téléphone a fourni un fix récent (de moins de
     * [POSITION_STALE_MS]) ou si la passerelle NMEA envoie la position du bateau.
     */
    private fun hasActivePosition(): Boolean {
        val lastFix = gpsProvider?.lastKnownLocation
        if (lastFix != null) return System.currentTimeMillis() - lastFix.time < POSITION_STALE_MS
        return gatewayMarker?.isEnabled == true
    }

    /** Bouton Position GPS : fond vert si une position est disponible, rouge sinon. */
    private fun updateLocateButtonColor() {
        val colorRes = if (hasActivePosition()) R.color.gps_active_green else R.color.gps_inactive_red
        binding.fabLocate.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
    }

    /** (Re)configure la source de position selon les réglages actuels — appelé au démarrage et après les réglages. */
    private fun setupPositionSource() {
        locationOverlay?.disableMyLocation()
        locationOverlay?.let { binding.mapView.overlays.remove(it) }
        locationOverlay = null
        gpsProvider = null

        gatewaySpeedKn = null
        gatewayMarker?.let { binding.mapView.overlays.remove(it) }
        gatewayMarker = null
        lastMarkerLat = Double.NaN
        lastMarkerLon = Double.NaN
        lastMarkerCog = null

        if (!gatewayPositionActive()) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
            ) {
                enableMyLocation()
            } else {
                requestLocationPermission.launch(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        } else {
            startGatewayClient()
        }
        binding.mapView.invalidate()
    }

    private fun enableMyLocation() {
        val provider = GpsMyLocationProvider(this)
        gpsProvider = provider
        val overlay = MyLocationNewOverlay(provider, binding.mapView)
        val boatBitmap = vectorToBitmap(prefs.boatIcon.drawable, 96)
        overlay.setDirectionArrow(boatBitmap, boatBitmap)
        overlay.enableMyLocation()
        binding.mapView.overlays.add(overlay)
        locationOverlay = overlay
    }

    /**
     * Le bateau sur la carte quand la source de position est la passerelle : un marqueur masqué
     * tant qu'aucune position n'est reçue, ensuite déplacé par [onNmeaState] (une seule liaison
     * avec la passerelle, partagée avec le pilote et les données NMEA — voir [PilotViewModel]).
     */
    private fun startGatewayClient() {
        val marker = Marker(binding.mapView).apply {
            icon = scaledIconDrawable(prefs.boatIcon.drawable)
            relatedObject = prefs.boatIcon.drawable
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
            isEnabled = false
        }
        binding.mapView.overlays.add(marker)
        gatewayMarker = marker
        // Position déjà connue (liaison ouverte avant) : on l'affiche tout de suite.
        onNmeaState(vm.ui.value)
    }

    private fun vectorToBitmap(resId: Int, sizePx: Int): Bitmap {
        val drawable = ContextCompat.getDrawable(this, resId)!!
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bitmap
    }

    /** Facteur d'échelle des icônes de la carte (Réglages > Affichage), 0.5–2.0. */
    private fun iconScaleFactor(): Float = prefs.mapIconScale

    /**
     * Icône de marqueur à l'échelle choisie : le drawable vectoriel est rasterisé à
     * sa taille intrinsèque × [iconScaleFactor], pour que bateau, waypoints, ancre, MOB
     * et repère temporaire grandissent/rétrécissent ensemble.
     */
    private fun scaledIconDrawable(resId: Int): Drawable {
        val base = ContextCompat.getDrawable(this, resId)!!
        val sizePx = (base.intrinsicWidth.coerceAtLeast(1) * iconScaleFactor()).roundToInt()
        return BitmapDrawable(resources, vectorToBitmap(resId, sizePx))
    }

    /** Réapplique l'échelle des icônes à tous les marqueurs existants et à l'overlay AIS. */
    private fun applyIconScale() {
        val markers = buildList {
            addAll(waypointMarkers)
            listOfNotNull(gatewayMarker, anchorMarker, mobMarker, previewMarker).forEach { add(it) }
        }
        for (m in markers) {
            (m.relatedObject as? Int)?.let { m.icon = scaledIconDrawable(it) }
        }
        aisOverlay.iconScale = iconScaleFactor()
        binding.mapView.invalidate()
    }

    // --- Navigation : waypoints et route ---

    private fun addWaypoint(point: GeoPoint, announce: Boolean = true, customName: String? = null) {
        val previous = waypoints.lastOrNull()
        waypoints.add(point)
        val index = waypoints.size

        val segmentNm = previous?.let { it.distanceToAsDouble(point) / 1852.0 }
        val totalNm = totalRouteDistanceNm()

        val marker = Marker(binding.mapView).apply {
            position = point
            title = customName ?: "Waypoint $index"
            icon = scaledIconDrawable(R.drawable.ic_waypoint)
            relatedObject = R.drawable.ic_waypoint
            snippet = waypointSnippet(segmentNm, totalNm)
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            // Ne consomme jamais le tap lui-même : c'est le MapEventsOverlay (singleTapConfirmedHelper)
            // qui gère la sélection, avec une zone de tolérance bien plus généreuse que le test de
            // collision natif d'osmdroid (limité aux pixels exacts de l'icône).
            setOnMarkerClickListener { _, _ -> false }
        }
        binding.mapView.overlays.add(marker)
        waypointMarkers.add(marker)

        if (routeLine == null) {
            val line = Polyline().apply {
                outlinePaint.color = Color.parseColor("#F0A93B")
                outlinePaint.strokeWidth = 6f
            }
            binding.mapView.overlays.add(line)
            routeLine = line
        }
        routeLine?.setPoints(waypoints)
        binding.mapView.invalidate()
        updateInfoPill()

        if (announce && segmentNm != null) {
            val cruisingSpeed = prefs.cruisingSpeedKn
            val message = if (cruisingSpeed > 0f) {
                getString(
                    R.string.waypoint_added_fmt, waypoints.size, segmentNm, totalNm,
                    formatDuration(totalNm / cruisingSpeed)
                )
            } else {
                getString(R.string.waypoint_added_simple_fmt, waypoints.size, segmentNm, totalNm)
            }
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    /** Texte de la bulle d'un waypoint : distance parcourue et estimation de durée à la vitesse de croisière. */
    private fun waypointSnippet(segmentNm: Double?, totalNm: Double): String {
        if (segmentNm == null) return getString(R.string.waypoint_snippet_first)
        val cruisingSpeed = prefs.cruisingSpeedKn
        return if (cruisingSpeed > 0f) {
            getString(R.string.waypoint_snippet_fmt, segmentNm, totalNm, formatDuration(totalNm / cruisingSpeed))
        } else {
            getString(R.string.waypoint_snippet_simple_fmt, segmentNm, totalNm)
        }
    }

    /** Cherche un waypoint proche du point touché (pointe de l'épingle OU corps de l'icône, au-dessus). */
    private fun findNearbyWaypointIndex(geoPoint: GeoPoint): Int? {
        val projection = binding.mapView.projection
        val density = resources.displayMetrics.density
        // Zone de tolérance volontairement large (bien plus que l'icône elle-même) : au doigt,
        // sur un bateau qui bouge, il faut pouvoir viser un waypoint sans devoir être exact au pixel près.
        val thresholdPx = 56f * density
        val bodyOffsetPx = 22f * density // le corps de l'icône est dessiné au-dessus de la pointe
        val touchPx = Point()
        projection.toPixels(geoPoint, touchPx)
        var bestIndex: Int? = null
        var bestDistSq = Float.MAX_VALUE
        for (i in waypoints.indices) {
            val markerPx = Point()
            projection.toPixels(waypoints[i], markerPx)
            val dx = (touchPx.x - markerPx.x).toFloat()
            val dy = (touchPx.y - markerPx.y).toFloat()
            val tipSq = dx * dx + dy * dy
            val bodyDy = dy + bodyOffsetPx
            val bodySq = dx * dx + bodyDy * bodyDy
            val distSq = minOf(tipSq, bodySq)
            if (distSq <= thresholdPx * thresholdPx && distSq < bestDistSq) {
                bestDistSq = distSq
                bestIndex = i
            }
        }
        return bestIndex
    }

    /**
     * Vrai si [geoPoint] tombe assez près d'un des segments de la route tracée (entre deux
     * waypoints consécutifs) pour qu'on considère que l'utilisateur a touché « la route » elle-même.
     * Même logique de tolérance en pixels que [findNearbyWaypointIndex].
     */
    private fun isNearRouteLine(geoPoint: GeoPoint): Boolean {
        if (waypoints.size < 2) return false
        val projection = binding.mapView.projection
        val thresholdPx = 40f * resources.displayMetrics.density
        val touchPx = Point()
        projection.toPixels(geoPoint, touchPx)
        for (i in 1 until waypoints.size) {
            val a = Point().also { projection.toPixels(waypoints[i - 1], it) }
            val b = Point().also { projection.toPixels(waypoints[i], it) }
            val dx = (b.x - a.x).toFloat()
            val dy = (b.y - a.y).toFloat()
            val lenSq = dx * dx + dy * dy
            val t = if (lenSq > 0f) {
                (((touchPx.x - a.x).toFloat() * dx + (touchPx.y - a.y).toFloat() * dy) / lenSq).coerceIn(0f, 1f)
            } else 0f
            val closestX = a.x + t * dx
            val closestY = a.y + t * dy
            val distX = touchPx.x - closestX
            val distY = touchPx.y - closestY
            if (distX * distX + distY * distY <= thresholdPx * thresholdPx) return true
        }
        return false
    }

    /** Recalcule les distances affichées dans les bulles après un déplacement de waypoint. */
    private fun refreshWaypointSnippets() {
        for (i in waypoints.indices) {
            val marker = waypointMarkers.getOrNull(i) ?: continue
            if (i == 0) {
                marker.snippet = getString(R.string.waypoint_snippet_first)
            } else {
                val segmentNm = waypoints[i - 1].distanceToAsDouble(waypoints[i]) / 1852.0
                var cumulative = 0.0
                for (j in 1..i) cumulative += waypoints[j - 1].distanceToAsDouble(waypoints[j]) / 1852.0
                marker.snippet = waypointSnippet(segmentNm, cumulative)
            }
        }
    }

    /** Bulle affichée au tap sur un waypoint : distance et nom (renommer + sauvegarder).
     *  Pour le déplacer, on le glisse directement sur la carte (appui long dessus). */
    private fun showWaypointDialog(marker: Marker) {
        val input = EditText(this).apply {
            setText(marker.title)
            hint = getString(R.string.waypoint_name_hint)
        }
        AlertDialog.Builder(this)
            .setTitle(marker.title)
            .setMessage(marker.snippet)
            .setView(input)
            .setPositiveButton(R.string.waypoint_save) { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty()) {
                    marker.title = newName
                    WaypointStore.save(this, newName, GeoPoint(marker.position.latitude, marker.position.longitude))
                    Toast.makeText(this, getString(R.string.waypoint_saved_fmt, newName), Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun totalRouteDistanceNm(): Double {
        var total = 0.0
        for (i in 1 until waypoints.size) {
            total += waypoints[i - 1].distanceToAsDouble(waypoints[i]) / 1852.0
        }
        return total
    }

    /** Passe à l'étape suivante quand le bateau est arrivé près du waypoint visé. */
    private fun advanceWaypointProgress(from: GeoPoint) {
        while (nextWaypointIndex < waypoints.lastIndex &&
            from.distanceToAsDouble(waypoints[nextWaypointIndex]) / 1852.0 < ARRIVAL_RADIUS_NM
        ) {
            nextWaypointIndex++
        }
    }

    /** Distance restante en suivant les étapes qui restent (position → prochain waypoint → ... → destination). */
    private fun remainingRouteDistanceNm(from: GeoPoint): Double {
        if (waypoints.isEmpty()) return 0.0
        val idx = nextWaypointIndex.coerceIn(0, waypoints.lastIndex)
        var total = from.distanceToAsDouble(waypoints[idx]) / 1852.0
        for (i in idx + 1 until waypoints.size) {
            total += waypoints[i - 1].distanceToAsDouble(waypoints[i]) / 1852.0
        }
        return total
    }

    /** Distance en NM jusqu'au seul prochain waypoint visé (pas jusqu'à la destination finale). */
    private fun distanceToNextWaypointNm(from: GeoPoint): Double {
        if (waypoints.isEmpty()) return Double.NaN
        val idx = nextWaypointIndex.coerceIn(0, waypoints.lastIndex)
        return from.distanceToAsDouble(waypoints[idx]) / 1852.0
    }

    // --- Mode navigation : vitesse, distance et temps restants jusqu'au dernier waypoint ---

    private fun toggleNavigationMode() {
        if (navigationActive) stopNavigation() else startNavigation()
    }

    private fun startNavigation() {
        navigationActive = true
        binding.fabNavMode.setIconResource(R.drawable.ic_stop)
        // Texte court dans le menu déplié (bouton flottant) : "Démarrer la navigation" en entier
        // ne s'affiche pas bien à cet endroit. Le menu de la barre d'outils garde le texte complet.
        binding.fabNavMode.text = getString(R.string.fab_stop_navigation)
        updateInfoPill()
        // Le suivi démarre tout de suite, même si la carte avait été déplacée avant.
        followPausedUntil = 0L
        navHandler.post(navRunnable)
        navHandler.post(followRunnable)
    }

    private fun stopNavigation() {
        navigationActive = false
        navHandler.removeCallbacksAndMessages(null)
        // Plus de route à suivre pour le pilote : une dernière phrase RMB « void » prévient le
        // ST2000, et la liaison passerelle redevient facultative.
        if (navDataNeeded) {
            navDataNeeded = false
            vm.sendNavRmb("", NavSender.rmbVoid())
            updateConnections()
        }
        vm.setGuidance(null)
        binding.fabNavMode.setIconResource(R.drawable.ic_play)
        binding.fabNavMode.text = getString(R.string.fab_start_navigation)
        updateInfoPill()
        updateNavOverlays()
    }

    /**
     * Cap du bateau pour la flèche : compas (pilote ou NMEA) s'il est reçu, sinon route fond du GPS
     * (passerelle ou téléphone) tant que le bateau avance, sinon inconnu.
     */
    private fun currentHeadingDeg(): Float? {
        val ui = vm.ui.value
        val now = System.currentTimeMillis()
        val compass = ui.compass
        if (compass != null && now - ui.compassAt < 5_000) return compass.toFloat()
        val g = ui.gps
        if (gatewayPositionActive()) {
            if (g != null && g.fix && now - g.at < 10_000 && (g.sog ?: 0.0) >= MIN_SPEED_FOR_COURSE_KN) {
                return g.cog?.toFloat()
            }
            return null
        }
        val loc = gpsProvider?.lastKnownLocation
        if (loc != null && loc.hasBearing() && loc.hasSpeed() && loc.speed * MPS_TO_KNOTS >= MIN_SPEED_FOR_COURSE_KN) {
            return loc.bearing
        }
        return null
    }

    /**
     * Pendant la navigation : met à jour la flèche de cap et la ligne vers le prochain waypoint, et
     * recentre la carte sur le bateau (sauf si l'utilisateur vient de la déplacer à la main).
     * Hors navigation, efface la flèche.
     */
    private fun updateNavOverlays() {
        val overlay = headingOverlay
        if (!navigationActive) {
            overlay.position = null
            overlay.headingDeg = null
            overlay.targetPosition = null
            binding.mapView.invalidate()
            return
        }
        val here = currentPosition()
        overlay.position = here
        overlay.headingDeg = if (here != null) currentHeadingDeg() else null
        overlay.targetPosition = if (here != null && waypoints.isNotEmpty()) {
            waypoints[nextWaypointIndex.coerceIn(0, waypoints.lastIndex)]
        } else {
            null
        }
        if (here != null && SystemClock.uptimeMillis() >= followPausedUntil) {
            binding.mapView.controller.setCenter(here)
        }
        binding.mapView.invalidate()
    }

    /** Le bandeau flottant affiche les infos de navigation en direct si actif, sinon les
     *  caractéristiques de la route en préparation (distance, durée estimée), ou rien du tout. */
    private fun updateInfoPill() {
        when {
            navigationActive -> {
                binding.navInfoText.visibility = View.VISIBLE
                updateNavigationInfo()
            }
            waypoints.isNotEmpty() -> {
                binding.navInfoText.visibility = View.VISIBLE
                updateRouteSummary()
            }
            else -> {
                binding.navInfoText.visibility = View.GONE
            }
        }
    }

    private fun updateRouteSummary() {
        val totalNm = totalRouteDistanceNm()
        val cruisingSpeed = prefs.cruisingSpeedKn
        applyNavBannerScale()
        binding.navInfoText.text = if (cruisingSpeed > 0f) {
            getString(R.string.route_summary_fmt, totalNm, formatDuration(totalNm / cruisingSpeed))
        } else {
            getString(R.string.route_summary_simple_fmt, totalNm)
        }
    }

    /** Vitesse actuelle en nœuds, peu importe la source (GPS interne ou passerelle NMEA). */
    private fun currentSpeedKn(): Double? {
        val loc = gpsProvider?.lastKnownLocation
        if (loc != null && loc.hasSpeed()) return loc.speed * MPS_TO_KNOTS
        return gatewaySpeedKn
    }

    /** Applique la taille choisie dans Réglages > Navigation au bandeau (texte + padding). */
    private fun applyNavBannerScale() {
        val scale = prefs.navBannerScale
        val baseText = 14f
        val basePad = 10f
        binding.navInfoText.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, baseText * scale)
        val pad = (basePad * scale * resources.displayMetrics.density).toInt()
        binding.navInfoText.setPadding(pad, pad, pad, pad)
    }

    /**
     * Construit le bandeau navigation à partir des 1 à 3 éléments choisis dans
     * Réglages > Navigation (voir [AppPrefs.navBannerFields]). Un élément qu'on ne peut pas
     * calculer pour l'instant (pas de position, pas de route, vitesse inconnue…) s'affiche
     * avec sa valeur à "--" plutôt que de faire disparaître tout le bandeau.
     */
    private fun updateNavigationInfo() {
        applyNavBannerScale()
        val speedKn = currentSpeedKn()
        val destination = waypoints.lastOrNull()
        val here = if (destination != null) currentPosition() else null
        if (here != null) advanceWaypointProgress(here)

        val distToNextWp = here?.let { distanceToNextWaypointNm(it) } ?: Double.NaN
        val distToArrival = here?.let { remainingRouteDistanceNm(it) } ?: Double.NaN
        val timeToNextWp = timeForDistance(distToNextWp, speedKn)
        val timeToArrival = timeForDistance(distToArrival, speedKn)

        // Mode Track du pilote : l'appli joue le rôle du traceur et envoie au ST2000, à la même
        // cadence que le bandeau, la phrase RMB du waypoint courant (waypoint visé, relèvement,
        // distance, écart de route XTE). C'est ce que le mode Track attend pour tenir la route.
        val needNavData = navigationActive && waypoints.isNotEmpty()
        if (needNavData != navDataNeeded) {
            navDataNeeded = needNavData
            updateConnections()
        }
        val targetWp = waypoints.getOrNull(nextWaypointIndex)
        if (here != null && targetWp != null && !distToNextWp.isNaN()) {
            val originWp = waypoints.getOrNull(nextWaypointIndex - 1)
            val navLabel = "Route → WPT " + (nextWaypointIndex + 1) + " • " +
                "%.2f".format(distToNextWp) + " M" +
                (if (distToNextWp < ARRIVAL_RADIUS_NM) " • arrivé" else "")
            vm.sendNavRmb(
                navLabel,
                NavSender.rmb(
                    from = here,
                    legOrigin = originWp ?: here,
                    originId = if (originWp != null) "WPT" + nextWaypointIndex else "START",
                    destId = "WPT" + (nextWaypointIndex + 1),
                    target = targetWp,
                    sogKn = speedKn,
                    arrived = distToNextWp < ARRIVAL_RADIUS_NM,
                )
            )
        }

        // Guidage affiché dans le panneau pilote : cap à tenir vers le prochain waypoint, XTE, distances.
        if (here != null && targetWp != null && !distToNextWp.isNaN()) {
            val legOrigin = waypoints.getOrNull(nextWaypointIndex - 1) ?: here
            vm.setGuidance(
                RouteGuidance(
                    bearingDeg = NavSender.initialBearingDeg(here, targetWp).roundToInt().mod(360),
                    xteNm = NavSender.crossTrackNm(here, legOrigin, targetWp),
                    distToNextNm = distToNextWp,
                    remainingNm = distToArrival,
                    targetLabel = "WPT ${nextWaypointIndex + 1}",
                )
            )
        } else {
            vm.setGuidance(null)
        }

        // Vitesse de rapprochement (VMC) vers le prochain waypoint : SOG projetée sur le relèvement.
        val gpsNow = vm.ui.value.gps
        val cogDeg = gpsNow?.takeIf { it.fix && System.currentTimeMillis() - it.at < 10_000 }?.cog?.toDouble()
        val bearingToNext = if (here != null && targetWp != null) NavSender.initialBearingDeg(here, targetWp) else null
        val vmcKn = NavSender.closingSpeedKn(speedKn, cogDeg, bearingToNext)

        val parts = prefs.navBannerFields.map { field ->
            when (field) {
                AppPrefs.NavField.SPEED ->
                    getString(R.string.nav_field_speed_fmt, speedKn?.let { "%.1f".format(it) } ?: "--")
                AppPrefs.NavField.VMC_NEXT_WP ->
                    getString(R.string.nav_field_vmc_fmt, vmcKn?.let { "%.1f".format(it) } ?: "--")
                AppPrefs.NavField.TIME_NEXT_WP ->
                    getString(R.string.nav_field_time_next_wp_fmt, formatDuration(timeToNextWp))
                AppPrefs.NavField.DIST_NEXT_WP ->
                    getString(R.string.nav_field_dist_next_wp_fmt, formatDistanceNm(distToNextWp))
                AppPrefs.NavField.TIME_ARRIVAL ->
                    getString(R.string.nav_field_time_arrival_fmt, formatDuration(timeToArrival))
                AppPrefs.NavField.DIST_ARRIVAL ->
                    getString(R.string.nav_field_dist_arrival_fmt, formatDistanceNm(distToArrival))
                AppPrefs.NavField.ETA_CLOCK ->
                    getString(R.string.nav_field_eta_clock_fmt, formatClockAfter(timeToArrival))
            }
        }
        binding.navInfoText.text = if (parts.isNotEmpty()) {
            parts.joinToString("   •   ")
        } else {
            getString(R.string.settings_nav_fields_empty)
        }
    }

    /** Durée en heures pour parcourir [distanceNm] à la vitesse [speedKn] ; NaN si l'un des deux manque. */
    private fun timeForDistance(distanceNm: Double, speedKn: Double?): Double =
        if (speedKn != null && speedKn > 0.5 && !distanceNm.isNaN()) distanceNm / speedKn else Double.NaN

    private fun formatDistanceNm(nm: Double): String =
        if (nm.isNaN() || nm.isInfinite()) "--" else "%.1f NM".format(nm)

    private fun formatDuration(hours: Double): String {
        if (hours.isNaN() || hours.isInfinite() || hours < 0) return "--:--"
        val totalMinutes = (hours * 60).toInt()
        val h = totalMinutes / 60
        val m = totalMinutes % 60
        return if (h > 0) "%dh%02d".format(h, m) else "%d min".format(m)
    }

    /** Heure d'horloge (HH:mm, heure du téléphone) dans [hours] heures à partir de maintenant. */
    private fun formatClockAfter(hours: Double): String {
        if (hours.isNaN() || hours.isInfinite() || hours < 0) return "--:--"
        val cal = java.util.Calendar.getInstance()
        cal.add(java.util.Calendar.MINUTE, (hours * 60).toInt())
        return java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(cal.time)
    }

    private fun promptSaveRoute() {
        if (waypoints.size < 2) {
            Toast.makeText(this, getString(R.string.route_too_short), Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(this).apply { hint = getString(R.string.route_name_hint) }
        AlertDialog.Builder(this)
            .setTitle(R.string.action_save_route)
            .setView(input)
            .setPositiveButton(R.string.settings_save) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    val names = waypointMarkers.map { it.title ?: "" }
                    RouteStore.save(this, name, waypoints, names)
                    Toast.makeText(this, getString(R.string.route_saved_fmt, name), Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun promptLoadRoute() {
        val summaries = RouteStore.listWithSummary(this)
        if (summaries.isEmpty()) {
            Toast.makeText(this, getString(R.string.no_saved_routes), Toast.LENGTH_SHORT).show()
            return
        }
        val cruisingSpeed = prefs.cruisingSpeedKn
        val labels = summaries.map { s ->
            if (cruisingSpeed > 0f) {
                getString(R.string.route_list_item_fmt, s.name, s.distanceNm, formatDuration(s.distanceNm / cruisingSpeed))
            } else {
                getString(R.string.route_list_item_simple_fmt, s.name, s.distanceNm)
            }
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.action_load_route)
            .setItems(labels.toTypedArray()) { _, which -> loadRoute(summaries[which].name) }
            .setNeutralButton(R.string.action_delete_route) { _, _ -> promptDeleteRoute() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun promptDeleteRoute() {
        val names = RouteStore.list(this)
        if (names.isEmpty()) {
            Toast.makeText(this, getString(R.string.no_saved_routes), Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.action_delete_route)
            .setItems(names.toTypedArray()) { _, which ->
                val name = names[which]
                AlertDialog.Builder(this)
                    .setTitle(name)
                    .setMessage(getString(R.string.confirm_delete_route_fmt, name))
                    .setPositiveButton(R.string.action_delete_route) { _, _ ->
                        RouteStore.delete(this, name)
                        Toast.makeText(this, getString(R.string.route_deleted_fmt, name), Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            .show()
    }

    private fun loadRoute(name: String) {
        clearWaypoints()
        val points = RouteStore.load(this, name)
        points.forEach { addWaypoint(it.point, announce = false, customName = it.name) }
        if (points.isNotEmpty()) {
            binding.mapView.controller.animateTo(points.last().point)
            Toast.makeText(
                this,
                getString(R.string.route_loaded_fmt, name, points.size, totalRouteDistanceNm()),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun clearWaypoints() {
        vm.setGuidance(null)
        previewMarker?.let { binding.mapView.overlays.remove(it) }
        previewMarker = null
        nextWaypointIndex = 0
        draggingIndex = null
        waypoints.clear()
        waypointMarkers.forEach { binding.mapView.overlays.remove(it) }
        waypointMarkers.clear()
        routeLine?.let { binding.mapView.overlays.remove(it) }
        routeLine = null
        binding.mapView.invalidate()
        updateInfoPill()
    }

    private fun removeLastWaypoint() {
        if (waypoints.isEmpty()) return
        waypoints.removeAt(waypoints.lastIndex)
        waypointMarkers.removeAt(waypointMarkers.lastIndex).let { binding.mapView.overlays.remove(it) }
        if (waypoints.isEmpty()) {
            routeLine?.let { binding.mapView.overlays.remove(it) }
            routeLine = null
            nextWaypointIndex = 0
        } else {
            routeLine?.setPoints(waypoints)
            nextWaypointIndex = nextWaypointIndex.coerceIn(0, waypoints.lastIndex)
        }
        val dragging = draggingIndex
        if (dragging != null && dragging >= waypoints.size) draggingIndex = null
        vm.setGuidance(null)
        binding.mapView.invalidate()
        updateInfoPill()
        Toast.makeText(this, getString(R.string.last_waypoint_removed), Toast.LENGTH_SHORT).show()
    }

    // --- Trace enregistrée ---

    private fun addTrackPoint(point: GeoPoint) {
        trackPointsList.add(TrackPoint(point, System.currentTimeMillis()))
        if (trackLine == null) {
            val line = Polyline().apply {
                outlinePaint.color = Color.parseColor("#1976D2")
                outlinePaint.strokeWidth = 6f
            }
            binding.mapView.overlays.add(line)
            trackLine = line
        }
        trackLine?.setPoints(trackPointsList.map { it.point })
        binding.mapView.invalidate()
    }

    private fun toggleTrackRecording() {
        if (!isRecordingTrack) {
            isRecordingTrack = true
            trackPointsList.clear()
            trackLine?.let { binding.mapView.overlays.remove(it) }
            trackLine = null
            binding.fabTrackToggle.setIconResource(R.drawable.ic_stop)
            binding.fabTrackToggle.text = getString(R.string.track_stop_label)
            trackHandler.post(trackRunnable)
            Toast.makeText(this, getString(R.string.track_started), Toast.LENGTH_SHORT).show()
        } else {
            isRecordingTrack = false
            binding.fabTrackToggle.setIconResource(R.drawable.ic_record)
            binding.fabTrackToggle.text = getString(R.string.track_start_label)
            val saved = GpxWriter.save(this, trackPointsList)
            if (saved != null) {
                Toast.makeText(this, getString(R.string.track_saved_fmt, saved.name), Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, getString(R.string.track_too_short), Toast.LENGTH_SHORT).show()
            }
        }
    }

    // --- Menu Traces : voir une trace sauvegardée sur la carte, la renommer, la supprimer ---

    private fun showSavedTracks() {
        val saved = TrackStore.list(this)
        if (saved.isEmpty()) {
            Toast.makeText(this, getString(R.string.no_saved_tracks), Toast.LENGTH_LONG).show()
            return
        }
        val labels = saved.map {
            getString(R.string.track_list_item_fmt, it.name, it.distanceNm, it.pointCount)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.tracks_saved_title)
            .setItems(labels.toTypedArray()) { _, which -> showSavedTrackActions(saved[which]) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showSavedTrackActions(track: SavedTrack) {
        val items = arrayOf(
            getString(R.string.track_action_view),
            getString(R.string.track_action_rename),
            getString(R.string.action_delete)
        )
        AlertDialog.Builder(this)
            .setTitle(track.name)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showSavedTrackOnMap(track)
                    1 -> promptRenameTrack(track)
                    2 -> confirmDeleteTrack(track)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Dessine la trace sauvegardée sur la carte (en plus de la trace en cours d'enregistrement, s'il y en a une) et centre dessus. */
    private fun showSavedTrackOnMap(track: SavedTrack) {
        val points = TrackStore.points(track.file)
        if (points.isEmpty()) {
            Toast.makeText(this, getString(R.string.track_too_short), Toast.LENGTH_SHORT).show()
            return
        }
        viewedTrackLine?.let { binding.mapView.overlays.remove(it) }
        val line = Polyline().apply {
            outlinePaint.color = Color.parseColor("#8E24AA") // violet, pour la distinguer de la trace en cours (bleu)
            outlinePaint.strokeWidth = 6f
            setPoints(points)
        }
        binding.mapView.overlays.add(line)
        viewedTrackLine = line
        binding.mapView.controller.animateTo(points[points.size / 2])
        binding.mapView.invalidate()
    }

    private fun promptRenameTrack(track: SavedTrack) {
        val input = EditText(this).apply { setText(track.name) }
        AlertDialog.Builder(this)
            .setTitle(R.string.track_rename_title)
            .setView(input)
            .setPositiveButton(R.string.track_action_rename) { _, _ ->
                val newName = input.text.toString()
                val renamed = TrackStore.rename(this, track, newName)
                if (renamed != null) {
                    Toast.makeText(this, getString(R.string.track_renamed_fmt, renamed.nameWithoutExtension), Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, getString(R.string.track_rename_error), Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmDeleteTrack(track: SavedTrack) {
        AlertDialog.Builder(this)
            .setTitle(track.name)
            .setMessage(getString(R.string.confirm_delete_track_fmt, track.name))
            .setPositiveButton(R.string.action_delete) { _, _ ->
                TrackStore.delete(track)
                Toast.makeText(this, getString(R.string.track_deleted_fmt, track.name), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // --- Route automatique (évite la terre) ---

    private fun startAutoRoutePicker() {
        if (currentChartFiles.isEmpty() || currentChartInfos.isEmpty()) {
            Toast.makeText(this, getString(R.string.auto_route_no_chart), Toast.LENGTH_SHORT).show()
            return
        }
        autoRouteStep = 1
        autoRouteStart = null
        Toast.makeText(this, getString(R.string.auto_route_tap_start), Toast.LENGTH_SHORT).show()
    }

    /** « Aller vers » (menu) : touche la destination sur la carte ; route automatique depuis le bateau. */
    private fun startGoToPicker() {
        if (currentPosition() == null) {
            Toast.makeText(this, getString(R.string.goto_no_position), Toast.LENGTH_LONG).show()
            return
        }
        if (currentChartFiles.isEmpty() || currentChartInfos.isEmpty()) {
            Toast.makeText(this, getString(R.string.auto_route_no_chart), Toast.LENGTH_SHORT).show()
            return
        }
        autoRouteStep = 3
        Toast.makeText(this, getString(R.string.goto_tap_destination), Toast.LENGTH_LONG).show()
    }

    /** Route automatique de la position GPS du bateau jusqu'à [destination]. */
    private fun goTo(destination: GeoPoint, destinationName: String? = null) {
        val here = currentPosition()
        if (here == null) {
            Toast.makeText(this, getString(R.string.goto_no_position), Toast.LENGTH_LONG).show()
            return
        }
        if (currentChartFiles.isEmpty() || currentChartInfos.isEmpty()) {
            Toast.makeText(this, getString(R.string.auto_route_no_chart), Toast.LENGTH_SHORT).show()
            return
        }
        runAutoRoute(here, destination, nameEnds = true, endName = destinationName)
    }

    // --- Menu Waypoints : voir les waypoints sauvegardés, route automatique vers l'un d'eux, supprimer ---

    private fun showSavedWaypoints() {
        val saved = WaypointStore.list(this)
        if (saved.isEmpty()) {
            Toast.makeText(this, getString(R.string.no_saved_waypoints), Toast.LENGTH_LONG).show()
            return
        }
        val labels = saved.map {
            getString(R.string.waypoint_list_item_fmt, it.name, it.point.latitude, it.point.longitude)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.waypoints_saved_title)
            .setItems(labels.toTypedArray()) { _, which -> showSavedWaypointActions(saved[which]) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showSavedWaypointActions(sp: SavedPoint) {
        val items = arrayOf(
            getString(R.string.waypoint_action_view),
            getString(R.string.waypoint_action_route),
            getString(R.string.action_delete)
        )
        AlertDialog.Builder(this)
            .setTitle(sp.name)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showSavedWaypointOnMap(sp)
                    1 -> goTo(sp.point, sp.name)
                    2 -> confirmDeleteSavedWaypoint(sp)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Centre la carte sur le waypoint sauvegardé et y pose un repère temporaire. */
    private fun showSavedWaypointOnMap(sp: SavedPoint) {
        previewMarker?.let { binding.mapView.overlays.remove(it) }
        val marker = Marker(binding.mapView).apply {
            position = sp.point
            title = sp.name
            icon = scaledIconDrawable(R.drawable.ic_waypoint)
            relatedObject = R.drawable.ic_waypoint
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
        }
        binding.mapView.overlays.add(marker)
        previewMarker = marker
        binding.mapView.controller.animateTo(sp.point)
        marker.showInfoWindow()
        binding.mapView.invalidate()
    }

    private fun confirmDeleteSavedWaypoint(sp: SavedPoint) {
        AlertDialog.Builder(this)
            .setTitle(sp.name)
            .setMessage(getString(R.string.confirm_delete_waypoint_fmt, sp.name))
            .setPositiveButton(R.string.action_delete) { _, _ ->
                WaypointStore.delete(this, sp.name)
                Toast.makeText(this, getString(R.string.waypoint_deleted_fmt, sp.name), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun runAutoRoute(start: GeoPoint, end: GeoPoint, nameEnds: Boolean = false, endName: String? = null) {
        val files = currentChartFiles.takeIf { it.isNotEmpty() } ?: return
        val infos = currentChartInfos.takeIf { it.isNotEmpty() } ?: return
        // Le routage doit couvrir la plage de zoom la plus large parmi les cartes chargées.
        val minZoom = infos.minOf { it.minZoom }
        val maxZoom = infos.maxOf { it.maxZoom }
        Toast.makeText(this, getString(R.string.auto_route_computing), Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val computed = AutoRouter.computeRoute(files, minZoom, maxZoom, start, end)
                // Le départ et l'arrivée sont exactement les points demandés (le calcul, lui, travaille
                // sur les centres de cases de la grille).
                val points = if (computed.size >= 2) {
                    listOf(start) + computed.subList(1, computed.size - 1) + listOf(end)
                } else {
                    listOf(start, end)
                }
                runOnUiThread {
                    clearWaypoints()
                    points.forEachIndexed { i, p ->
                        val name = when {
                            !nameEnds -> null
                            i == 0 -> getString(R.string.waypoint_name_start)
                            i == points.lastIndex -> endName ?: getString(R.string.waypoint_name_destination)
                            else -> null
                        }
                        addWaypoint(p, announce = false, customName = name)
                    }
                    binding.mapView.controller.animateTo(end)
                    Toast.makeText(
                        this,
                        getString(R.string.auto_route_done_fmt, points.size, totalRouteDistanceNm()),
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(
                        this,
                        getString(R.string.auto_route_error_fmt, e.message ?: ""),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    // --- Chargement de carte(s) MBTiles ---

    /**
     * Charge une ou plusieurs cartes MBTiles en même temps. Pour une tuile donnée, osmdroid
     * interroge les archives dans l'ordre de la liste et s'arrête à la première qui répond :
     * la 1ère carte de [files] est donc prioritaire là où elle a des données, et les suivantes
     * ne comblent que ses trous de couverture (utile pour une carte détaillée d'un mouillage
     * posée sur une carte plus large qui couvre le reste de la zone).
     */
    /**
     * [centerOnChart] : vrai pour recentrer la carte sur le centre inscrit dans le fichier
     * MBTiles (utile après un changement de cartes dans les réglages) ; faux au démarrage, où
     * l'affichage reste sur le dernier point GPS connu ou sur le point par défaut (Bastia).
     */
    private suspend fun loadCharts(files: List<File>, centerOnChart: Boolean = true) {
        if (files.isEmpty()) {
            currentChartFiles = emptyList()
            currentChartInfos = emptyList()
            // On ne remet pas tileProvider a null : osmdroid planterait au prochain rendu (NPE).
            binding.mapView.invalidate()
            return
        }
        showChartLoading()
        try {
            // Ouverture des MBTiles hors du thread principal : les grosses cartes peuvent prendre
            // plusieurs secondes, et l'indicateur (avec son compte à rebours visuel) doit rester fluide.
            val loaded = withContext(Dispatchers.IO) {
                val infos = ArrayList<MbtilesInfo>()
                val archives = ArrayList<org.osmdroid.tileprovider.modules.IArchiveFile>()
                var failedCount = 0
                for (file in files) {
                    try {
                        infos.add(MbtilesInfo.read(file))
                        archives.add(MBTilesFileArchive.getDatabaseFileArchive(file))
                    } catch (e: Exception) {
                        failedCount++ // carte illisible : on continue avec les autres plutôt que tout bloquer
                    }
                }
                Triple(infos, archives, failedCount)
            }
            val infos = loaded.first
            val archives = loaded.second
            val failedCount = loaded.third
            if (infos.isEmpty()) {
                hideChartLoadingSilently()
                Toast.makeText(this, getString(R.string.chart_load_error), Toast.LENGTH_LONG).show()
                return
            }

            val firstFormat = infos.first().format
            val extension = if (firstFormat.startsWith("jpg") || firstFormat.startsWith("jpeg")) ".jpg" else ".png"
            val minZoom = infos.minOf { it.minZoom }
            val maxZoom = infos.maxOf { it.maxZoom }

            val tileSource = XYTileSource(
                "mbtiles-${files.joinToString("-") { it.lastModified().toString() }}",
                minZoom,
                maxZoom,
                256,
                extension,
                arrayOf()
            )

            val archiveModule = MapTileFileArchiveProvider(
                SimpleRegisterReceiver(this),
                tileSource,
                archives.toTypedArray()
            )
            // MapTileFileArchiveProvider n'est qu'un module fournisseur de tuiles ; MapView attend
            // un MapTileProviderBase complet, donc on l'enveloppe dans un MapTileProviderArray.
            val provider = MapTileProviderArray(
                tileSource,
                SimpleRegisterReceiver(this),
                arrayOf(archiveModule)
            )

            binding.mapView.tileProvider = provider
            binding.mapView.setUseDataConnection(false)

            if (centerOnChart) {
                val firstWithCenter = infos.firstOrNull { it.centerLat != null && it.centerLon != null }
                if (firstWithCenter?.centerLat != null && firstWithCenter.centerLon != null) {
                    binding.mapView.controller.setCenter(GeoPoint(firstWithCenter.centerLat, firstWithCenter.centerLon))
                    binding.mapView.controller.setZoom((firstWithCenter.centerZoom ?: firstWithCenter.minZoom).toDouble())
                }
            }
            binding.mapView.invalidate()

            currentChartFiles = files
            currentChartInfos = infos
            hideChartLoading()
            if (failedCount > 0) {
                Toast.makeText(this, getString(R.string.chart_load_error), Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            hideChartLoadingSilently()
            Toast.makeText(this, getString(R.string.chart_load_error), Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Montre l'indicateur « Chargement de la carte… » et lance un compte du temps écoulé, mis à
     * jour chaque seconde jusqu'à [hideChartLoading].
     */
    private fun showChartLoading() {
        val indicator = binding.chartLoadingIndicator
        val startedAt = SystemClock.uptimeMillis()
        indicator.tag = startedAt
        indicator.visibility = View.VISIBLE
        binding.chartLoadingText.text = getString(R.string.chart_loading)
        chartLoadingHandler.post(object : Runnable {
            override fun run() {
                if (indicator.visibility == View.VISIBLE) {
                    val seconds = (SystemClock.uptimeMillis() - startedAt) / 1000
                    binding.chartLoadingText.text = getString(R.string.chart_loading_elapsed_fmt, seconds)
                    chartLoadingHandler.postDelayed(this, 1000)
                }
            }
        })
    }

    /** Masque l'indicateur sans afficher le temps total (erreur de chargement). */
    private fun hideChartLoadingSilently() {
        chartLoadingHandler.removeCallbacksAndMessages(null)
        binding.chartLoadingIndicator.visibility = View.GONE
    }

    /**
     * Masque l'indicateur et, si le chargement a duré au moins une seconde, affiche le temps
     * total en toast (ex. « Carte chargée en 3 s »).
     */
    private fun hideChartLoading() {
        val indicator = binding.chartLoadingIndicator
        val startedAt = indicator.tag as? Long
        chartLoadingHandler.removeCallbacksAndMessages(null)
        indicator.visibility = View.GONE
        val seconds = startedAt?.let { (SystemClock.uptimeMillis() - it) / 1000 } ?: 0L
        if (seconds >= 1) {
            Toast.makeText(this, getString(R.string.chart_loaded_in_fmt, seconds), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        binding.mapView.onResume()
        locationOverlay?.enableMyLocation()
        updateAnchorOverlay()
        // Si la surveillance tourne (ou vient d'être arrêtée depuis sa notification), on
        // relance le rafraîchissement périodique du marqueur et du cercle.
        controlsHandler.removeCallbacks(anchorOverlayRunnable)
        controlsHandler.postDelayed(anchorOverlayRunnable, 300)
        // Couleur du bouton Position GPS (vert = position reçue, rouge = aucune).
        updateLocateButtonColor()
        controlsHandler.removeCallbacks(locateColorRunnable)
        controlsHandler.postDelayed(locateColorRunnable, LOCATE_COLOR_INTERVAL_MS)
    }

    override fun onPause() {
        super.onPause()
        // Mémorise le dernier point GPS connu et le niveau de zoom : le prochain démarrage
        // ouvrira la carte directement à cet endroit.
        currentPosition()?.let {
            prefs.lastKnownLatitude = it.latitude
            prefs.lastKnownLongitude = it.longitude
        }
        prefs.lastKnownZoom = binding.mapView.zoomLevelDouble
        binding.mapView.onPause()
        locationOverlay?.disableMyLocation()
        controlsHandler.removeCallbacks(anchorOverlayRunnable)
        controlsHandler.removeCallbacks(locateColorRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
        trackHandler.removeCallbacksAndMessages(null)
        navHandler.removeCallbacksAndMessages(null)
        controlsHandler.removeCallbacksAndMessages(null)
    }

    companion object {
        private const val TRACK_INTERVAL_MS = 5000L
        private const val NAV_INTERVAL_MS = 2000L
        private const val FOLLOW_INTERVAL_MS = 500L
        private const val FOLLOW_RESUME_MS = 15_000L
        private const val MIN_SPEED_FOR_COURSE_KN = 0.5
        private const val CONTROLS_HIDE_DELAY_MS = 3000L
        private const val LOCATE_COLOR_INTERVAL_MS = 2000L
        private const val POSITION_STALE_MS = 2 * 60_000L
        private const val NAV_MARGIN_WITH_TOOLBAR_DP = 68
        private const val NAV_MARGIN_FULLSCREEN_DP = 12
        private const val MPS_TO_KNOTS = 1.9438444924574
        private const val ARRIVAL_RADIUS_NM = 0.1
    }
}
