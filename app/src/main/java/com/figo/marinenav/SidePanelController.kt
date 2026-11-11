package com.figo.marinenav

import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.figo.marinenav.databinding.ActivityMainBinding
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

/**
 * Panneau latéral de l'écran principal : à droite de la carte en paysage, sous la carte en portrait.
 * Il contient deux sections indépendantes, ouvertes à la demande depuis la barre d'outils :
 *  - « Pilote » : boussole, vitesse fond et boutons du pilote ST2000 (Standby, Auto, Track, Wind, ±1°, ±10°) ;
 *  - « Données NMEA » : rose des vents (apparent / réel) et liste des mesures reçues de la passerelle.
 * Fermé, il ne prend aucune place : la carte reprend tout l'écran.
 */
class SidePanelController(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val vm: PilotViewModel,
    private val prefs: AppPrefs,
    private val onOpenSettings: () -> Unit,
    /** Appelé quand une section s'ouvre ou se ferme (pour ouvrir / couper la liaison avec la passerelle). */
    private val onSectionsChanged: () -> Unit,
) {
    private val p = binding.sidePanel

    private var pal = PilotPalette.of(activity)
    private var ui: UiState = vm.ui.value
    private var now = System.currentTimeMillis()

    var pilotOpen = prefs.pilotPanelOpen
        private set
    var nmeaOpen = prefs.nmeaPanelOpen
        private set

    /** Lignes de la liste NMEA : titre -> TextView de valeur. */
    private val nmeaValues = LinkedHashMap<String, TextView>()
    private val nmeaLabels = ArrayList<TextView>()
    /** Titres des lignes du volet NMEA selon les éléments choisis dans les réglages. */
    private fun nmeaRowTitles(): List<String> = prefs.nmeaPanelFields.map { fieldTitle(it) }

    private fun fieldTitle(f: AppPrefs.NmeaField): String = when (f) {
        AppPrefs.NmeaField.SPEED -> "Vitesse fond"
        AppPrefs.NmeaField.COG -> "Route fond"
        AppPrefs.NmeaField.HEADING -> "Cap"
        AppPrefs.NmeaField.WIND_APPARENT -> "Vent apparent"
        AppPrefs.NmeaField.WIND_TRUE -> "Vent réel"
        AppPrefs.NmeaField.WATER_TEMP -> "Température de l'eau"
        AppPrefs.NmeaField.DEPTH -> "Profondeur"
        AppPrefs.NmeaField.XTE -> "Écart de route (XTE)"
        AppPrefs.NmeaField.POSITION -> "Position"
        AppPrefs.NmeaField.PILOT -> "Pilote"
        AppPrefs.NmeaField.WIND_ROSE -> ""
    }

    init {
        buildNmeaRows()

        p.btnPilotClose.setOnClickListener { setPilotOpen(false) }
        p.btnNmeaClose.setOnClickListener { setNmeaOpen(false) }
        p.btnPilotSettings.setOnClickListener { onOpenSettings() }
        p.btnNmeaFrames.setOnClickListener { showJournal() }

        p.btnMinus10.setOnClickListener { fire(PilotCommand.MINUS_10) }
        p.btnMinus1.setOnClickListener { fire(PilotCommand.MINUS_1) }
        p.btnPlus1.setOnClickListener { fire(PilotCommand.PLUS_1) }
        p.btnPlus10.setOnClickListener { fire(PilotCommand.PLUS_10) }
        // Standby : jamais de confirmation, c'est l'action de sécurité.
        p.btnStandby.setOnClickListener { fire(PilotCommand.STANDBY) }
        p.btnAuto.setOnClickListener { confirm(PilotCommand.AUTO) }
        p.btnTrack.setOnClickListener { confirm(PilotCommand.TRACK) }
        p.btnWind.setOnClickListener { confirm(PilotCommand.VANE) }

        binding.splitHandle.setOnTouchListener { v, ev -> onHandleTouch(v, ev) }

        applyPalette()
        applyLayout()

        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    vm.ui.collect {
                        ui = it
                        now = System.currentTimeMillis()
                        render()
                    }
                }
                // Rafraîchit une fois par seconde pour que les données périmées passent à « – ».
                launch {
                    while (true) {
                        delay(1_000)
                        now = System.currentTimeMillis()
                        render()
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------------
    // Ouverture / fermeture
    // ------------------------------------------------------------------------------------------

    fun setPilotOpen(open: Boolean) {
        if (pilotOpen == open) return
        pilotOpen = open
        prefs.pilotPanelOpen = open
        applyLayout()
        onSectionsChanged()
    }

    fun setNmeaOpen(open: Boolean) {
        if (nmeaOpen == open) return
        nmeaOpen = open
        prefs.nmeaPanelOpen = open
        applyLayout()
        onSectionsChanged()
    }

    fun togglePilot() = setPilotOpen(!pilotOpen)

    fun toggleNmea() = setNmeaOpen(!nmeaOpen)

    /** À rappeler après un changement d'orientation ou de thème. */
    fun onConfigurationChanged() {
        pal = PilotPalette.of(activity)
        applyPalette()
        applyLayout()
        render()
    }

    /** À rappeler au retour des réglages (échelles, boussole, messages : lus dans [AppPrefs]). */
    fun onSettingsChanged() {
        applyLayout()
        buildNmeaRows()
        applyNmeaFieldVisibility()
        render()
    }

    /** Part de l'écran occupée par le panneau (orientation courante), modifiée en direct pendant un glissement. */
    private fun panelFraction(): Float =
        if (isLandscape()) prefs.panelFractionLand else prefs.panelFractionPort

    private fun minFraction() = if (isLandscape()) 0.25f else 0.20f

    private fun maxFraction() = if (isLandscape()) 0.70f else 0.75f

    /** Applique les poids carte / panneau pour la proportion [fraction] du panneau. */
    private fun applyFraction(fraction: Float) {
        val mapLp = binding.mapContainer.layoutParams as LinearLayout.LayoutParams
        val panelLp = binding.sidePanelContainer.layoutParams as LinearLayout.LayoutParams
        mapLp.weight = 1f - fraction
        panelLp.weight = fraction
        binding.mapContainer.layoutParams = mapLp
        binding.sidePanelContainer.layoutParams = panelLp
    }

    /**
     * Glissement de la séparation : le panneau suit le doigt. La proportion est enregistrée au
     * relâchement, séparément pour le paysage (largeur) et le portrait (hauteur).
     */
    private fun onHandleTouch(v: View, ev: MotionEvent): Boolean {
        val landscape = isLandscape()
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                v.parent?.requestDisallowInterceptTouchEvent(true)
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val root = binding.rootSplit
                val loc = IntArray(2)
                root.getLocationOnScreen(loc)
                val handle = dp(HANDLE_DP)
                val fraction = if (landscape) {
                    (loc[0] + root.width - ev.rawX - handle / 2f) / (root.width - handle)
                } else {
                    (loc[1] + root.height - ev.rawY - handle / 2f) / (root.height - handle)
                }
                applyFraction(fraction.coerceIn(minFraction(), maxFraction()))
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val panelLp = binding.sidePanelContainer.layoutParams as LinearLayout.LayoutParams
                if (ev.actionMasked == MotionEvent.ACTION_UP) {
                    if (landscape) prefs.panelFractionLand = panelLp.weight else prefs.panelFractionPort = panelLp.weight
                }
                v.parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return true
    }

    private fun isLandscape(): Boolean =
        activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    /** Orientation carte | panneau, proportions et visibilité. */
    private fun applyLayout() {
        p.sectionPilot.visibility = if (pilotOpen) View.VISIBLE else View.GONE
        p.sectionNmea.visibility = if (nmeaOpen) View.VISIBLE else View.GONE
        val anyOpen = pilotOpen || nmeaOpen

        val root = binding.rootSplit
        val map = binding.mapContainer
        val panel = binding.sidePanelContainer
        val landscape = isLandscape()
        root.orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL

        val mapLp = map.layoutParams as LinearLayout.LayoutParams
        val panelLp = panel.layoutParams as LinearLayout.LayoutParams
        if (landscape) {
            mapLp.width = 0
            mapLp.height = LinearLayout.LayoutParams.MATCH_PARENT
            panelLp.width = 0
            panelLp.height = LinearLayout.LayoutParams.MATCH_PARENT
        } else {
            mapLp.width = LinearLayout.LayoutParams.MATCH_PARENT
            mapLp.height = 0
            panelLp.width = LinearLayout.LayoutParams.MATCH_PARENT
            panelLp.height = 0
        }
        map.layoutParams = mapLp
        panel.layoutParams = panelLp
        panel.visibility = if (anyOpen) View.VISIBLE else View.GONE
        // Proportion réglée par l'utilisateur (glissement de la séparation) ; panneau fermé = carte seule.
        if (anyOpen) {
            applyFraction(panelFraction())
        } else {
            mapLp.weight = 1f
            panelLp.weight = 0f
            map.layoutParams = mapLp
            panel.layoutParams = panelLp
        }

        // Poignée de séparation, orientée selon la disposition.
        val handle = binding.splitHandle
        handle.visibility = if (anyOpen) View.VISIBLE else View.GONE
        val handleLp = handle.layoutParams as LinearLayout.LayoutParams
        val gripLp = binding.splitGrip.layoutParams as FrameLayout.LayoutParams
        val handlePx = dp(HANDLE_DP).toInt()
        if (landscape) {
            handleLp.width = handlePx
            handleLp.height = LinearLayout.LayoutParams.MATCH_PARENT
            gripLp.width = dp(4f).toInt()
            gripLp.height = dp(48f).toInt()
        } else {
            handleLp.width = LinearLayout.LayoutParams.MATCH_PARENT
            handleLp.height = handlePx
            gripLp.width = dp(48f).toInt()
            gripLp.height = dp(4f).toInt()
        }
        handleLp.weight = 0f
        handle.layoutParams = handleLp
        binding.splitGrip.layoutParams = gripLp

        // Taille du bloc d'instruments (réglable dans les réglages).
        val block = prefs.blockScale
        val compass = prefs.compassScale
        val compassDp = (112f * block * compass).coerceIn(72f, 220f)
        val compassPx = dp(compassDp).toInt()
        p.compass.layoutParams = p.compass.layoutParams.apply {
            width = compassPx
            height = compassPx
        }
        p.compass.visibility = if (prefs.showCompass) View.VISIBLE else View.GONE
        p.txtHeadingBig.visibility = if (prefs.showCompass) View.GONE else View.VISIBLE
        p.txtHeadingBig.setTextSize(TypedValue.COMPLEX_UNIT_SP, 48f * block)
        p.txtSpeed.setTextSize(TypedValue.COMPLEX_UNIT_SP, 40f * block)
        p.txtSpeedUnit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f * block)
        p.txtCaption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * block)
    }

    private companion object {
        /** Épaisseur de la poignée de séparation (zone tactile confortable au doigt). */
        const val HANDLE_DP = 28f
    }

    private fun dp(v: Float): Float = v * activity.resources.displayMetrics.density

    // ------------------------------------------------------------------------------------------
    // Couleurs
    // ------------------------------------------------------------------------------------------

    private fun roundedBg(color: Int, radiusDp: Float = 16f) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp)
    }

    private fun applyPalette() {
        binding.sidePanelContainer.setBackgroundColor(pal.bg)
        binding.splitHandle.setBackgroundColor(pal.bar)
        binding.splitGrip.background = roundedBg(pal.inkDim, 2f)
        p.cardInstrument.background = roundedBg(pal.panel)
        p.cardNmea.background = roundedBg(pal.panel)

        p.txtLink.setTextColor(pal.inkDim)
        p.btnPilotSettings.setTextColor(pal.ink)
        p.btnPilotClose.setTextColor(pal.ink)
        p.txtNmeaTitle.setTextColor(pal.ink)
        p.btnNmeaFrames.setTextColor(pal.ink)
        p.btnNmeaClose.setTextColor(pal.ink)
        p.txtSpeedUnit.setTextColor(pal.inkDim)
        p.txtCaption.setTextColor(pal.inkDim)
        p.txtError.setTextColor(pal.port)
        p.txtHint.setTextColor(pal.inkDim)
        p.txtLastTx.setTextColor(pal.inkDim)
        p.txtNavTx.setTextColor(pal.track)
        p.txtGuidance.setTextColor(pal.track)
        p.xteHighway.setColors(pal.bar, pal.inkDim, pal.track, pal.inkDim)
        p.txtWindCaption.setTextColor(pal.ink)
        nmeaLabels.forEach { it.setTextColor(pal.inkDim) }
        nmeaValues.values.forEach { it.setTextColor(pal.ink) }

        styleButton(p.btnMinus10, pal.port)
        styleButton(p.btnMinus1, pal.port)
        styleButton(p.btnPlus1, pal.starboard)
        styleButton(p.btnPlus10, pal.starboard)
        styleButton(p.btnStandby, pal.standby)
        styleButton(p.btnAuto, pal.auto)
        styleButton(p.btnTrack, pal.track)
        styleButton(p.btnWind, pal.wind)

        p.windRose.setColors(pal.ink, pal.inkDim, pal.bg, pal.wind, pal.standby)
    }

    private fun styleButton(b: MaterialButton, color: Int) {
        val states = arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf())
        b.backgroundTintList = ColorStateList(states, intArrayOf(color, pal.panel))
        b.setTextColor(ColorStateList(states, intArrayOf(pal.onButton, pal.inkDim)))
    }

    // ------------------------------------------------------------------------------------------
    // Commandes
    // ------------------------------------------------------------------------------------------

    private fun fire(cmd: PilotCommand) {
        binding.root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        vm.send(cmd)
    }

    private fun confirm(cmd: PilotCommand) {
        val h = ui.frame?.heading
        val message = when (cmd) {
            PilotCommand.AUTO ->
                if (h != null) "Le pilote va tenir le cap actuel, ${h}°. Vérifie que la barre est libre."
                else "Le cap n'est pas reçu : le pilote tiendra le cap qu'il mesure lui-même. Vérifie que la barre est libre."
            PilotCommand.TRACK ->
                "Le pilote va suivre la route vers le waypoint actif. Il faut que le GPS ou le traceur envoie des données de navigation sur le bus SeaTalk, sinon la commande sera ignorée."
            PilotCommand.VANE ->
                "Le pilote va tenir l'angle de vent apparent actuel. Il faut un anémomètre SeaTalk sur le bus. Stabilise d'abord le bateau sur l'angle voulu."
            else -> ""
        }
        AlertDialog.Builder(activity)
            .setTitle("Engager le mode ${cmd.label} ?")
            .setMessage(message)
            .setPositiveButton("Engager") { _, _ -> fire(cmd) }
            .setNegativeButton("Annuler", null)
            .show()
    }

    // ------------------------------------------------------------------------------------------
    // Affichage
    // ------------------------------------------------------------------------------------------

    private data class HeadingInfo(val degrees: Int?, val caption: String)

    /** Cap affiché : compas du pilote ou NMEA en priorité, sinon route fond du GPS. */
    private fun headingInfo(): HeadingInfo {
        val compass = ui.compass
        val g = ui.gps
        val gpsCog = if (g != null && g.fix && now - g.at < 10_000) g.cog else null
        return when {
            compass != null && now - ui.compassAt < 5_000 -> HeadingInfo(compass, ui.compassKind.label)
            gpsCog != null -> HeadingInfo(
                gpsCog,
                if ((g?.sog ?: 0.0) < 1.0) "Route fond GPS (peu fiable à basse vitesse)" else "Route fond GPS",
            )
            else -> HeadingInfo(null, "Aucun cap reçu")
        }
    }

    private fun render() {
        if (!pilotOpen && !nmeaOpen) return
        if (pilotOpen) renderPilot()
        if (nmeaOpen) renderNmea()
    }

    private fun renderPilot() {
        val connected = ui.link == Link.CONNECTED
        val fresh = ui.frame != null && now - ui.lastFrameAt < 5_000
        // En UDP il n'y a pas de connexion : on n'envoie (hors Standby) que si des trames récentes arrivent.
        val linkOk = connected && (ui.protocol == AppPrefs.Protocol.TCP || fresh)

        // Ligne d'état de la liaison
        val (text, color) = if (ui.demo) {
            "MODE DÉMO · données simulées (aucune liaison avec le bateau)" to pal.standby
        } else if (ui.protocol == AppPrefs.Protocol.TCP) {
            when (ui.link) {
                Link.CONNECTED -> "TCP · connecté à ${ui.host}:${ui.port}" to pal.starboard
                Link.CONNECTING -> "TCP · connexion à ${ui.host}…" to pal.standby
                Link.DISCONNECTED -> "TCP · déconnecté" to pal.port
            }
        } else {
            val target = if (ui.host.isBlank()) "émetteur" else "${ui.host}:${ui.port}"
            val label = "UDP · écoute :${ui.listenPort} · envoi vers $target"
            when {
                ui.link == Link.DISCONNECTED -> label to pal.port
                fresh -> label to pal.starboard
                else -> label to pal.standby
            }
        }
        p.txtLink.text = text
        p.linkDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }

        // Boussole, cap, vitesse
        val info = headingInfo()
        val ring = when (if (fresh) ui.frame?.mode else null) {
            null -> pal.inkDim
            PilotMode.STANDBY -> pal.standby
            PilotMode.TRACK -> pal.track
            PilotMode.VANE -> pal.wind
            else -> pal.auto
        }
        p.compass.setColors(ring, pal.ink, pal.inkDim, pal.bg)
        p.compass.setHeading(info.degrees)
        p.txtHeadingBig.text = if (info.degrees != null) "${info.degrees}°" else "---°"
        p.txtHeadingBig.setTextColor(ring)
        val g = ui.gps
        val sog = if (g != null && g.fix && now - g.at < 10_000) g.sog else null
        p.txtSpeed.text = sog?.let { String.format(Locale.FRANCE, "%.1f", it) } ?: "–"
        p.txtSpeed.setTextColor(if (sog != null) pal.ink else pal.inkDim)
        p.txtCaption.text = info.caption

        // Boutons : mêmes règles d'activation que l'appli pilote d'origine.
        p.btnMinus10.isEnabled = linkOk
        p.btnMinus1.isEnabled = linkOk
        p.btnPlus1.isEnabled = linkOk
        p.btnPlus10.isEnabled = linkOk
        p.btnStandby.isEnabled = connected
        p.btnAuto.isEnabled = linkOk
        p.btnTrack.isEnabled = linkOk
        p.btnWind.isEnabled = linkOk

        // Erreurs (toujours) et messages de diagnostic (au choix dans les réglages)
        setTextOrHide(p.txtError, ui.error)
        var hint: String? = null
        var lastTx: String? = null
        if (prefs.showLogs) {
            if (connected && ui.frame == null) {
                hint = "Le pilote ne partage pas son état (aucune trame STALK 84 reçue) : mode et cap visé inconnus. " +
                    "Détail dans Données NMEA > Trames."
            }
            if (ui.lastTx.isNotEmpty()) lastTx = "Dernier envoi : " + ui.lastTx
        }
        if (prefs.garminEnabled) {
            val garmin = "Montre Garmin : " + vm.garminStatus.value.label +
                (if (ui.watchCmd.isNotEmpty()) " · dernière commande reçue : " + ui.watchCmd else "")
            hint = if (hint == null) garmin else "$hint\n$garmin"
        }
        setTextOrHide(p.txtHint, hint)
        setTextOrHide(p.txtLastTx, lastTx)
        // Envoi RMB actif (mode navigation + Track du pilote) : affiché tant que l'envoi est frais.
        val navTx = if (ui.navTx.isNotEmpty() && now - ui.navTxAt < 5_000) ui.navTx else null
        setTextOrHide(p.txtNavTx, navTx)
        // Guidage de la route active (mode navigation) : cap à tenir vers le prochain waypoint et distances.
        // (L'écart de route XTE est affiché dans le volet Données NMEA, avec sa visualisation « autoroute ».)
        val guidance = ui.guidance
        if (guidance != null) {
            p.txtGuidance.text = activity.getString(
                R.string.pilot_guidance_fmt,
                guidance.targetLabel,
                guidance.bearingDeg,
                guidance.distToNextNm,
                guidance.remainingNm,
            )
            p.txtGuidance.visibility = View.VISIBLE
        } else {
            p.txtGuidance.visibility = View.GONE
        }
    }

    private fun setTextOrHide(view: TextView, text: String?) {
        if (text.isNullOrEmpty()) {
            view.visibility = View.GONE
        } else {
            view.text = text
            view.visibility = View.VISIBLE
        }
    }

    // --- Données NMEA ---

    private fun buildNmeaRows() {
        p.nmeaRows.removeAllViews()
        nmeaValues.clear()
        nmeaLabels.clear()
        nmeaRowTitles().filter { it.isNotEmpty() }.forEach { title ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(4f).toInt(), 0, dp(4f).toInt())
            }
            val label = TextView(activity).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f)
            }
            val value = TextView(activity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f)
            }
            row.addView(label)
            row.addView(value)
            p.nmeaRows.addView(row)
            nmeaLabels.add(label)
            nmeaValues[title] = value
        }
    }

    private fun fmtWind(w: WindData?): String? {
        val a = w?.angleDeg
        val s = w?.speedKnots
        return if (w != null && a != null && s != null && now - w.at < 8_000) {
            "$a° · " + String.format(Locale.FRANCE, "%.1f nd", s)
        } else {
            null
        }
    }

    private fun fmtLatLon(lat: Double, lon: Double): String {
        fun part(v: Double, pos: String, neg: String, degDigits: Int): String {
            val hemi = if (v >= 0) pos else neg
            val a = abs(v)
            val deg = a.toInt()
            val min = (a - deg) * 60.0
            return String.format(Locale.FRANCE, "%0${degDigits}d°%06.3f'%s", deg, min, hemi)
        }
        return part(lat, "N", "S", 2) + "\n" + part(lon, "E", "O", 3)
    }

    /** Affiche/masque la rose des vents selon les éléments choisis. */
    private fun applyNmeaFieldVisibility() {
        p.windCard.visibility =
            if (AppPrefs.NmeaField.WIND_ROSE in prefs.nmeaPanelFields) View.VISIBLE else View.GONE
        p.xteCard.visibility =
            if (AppPrefs.NmeaField.XTE in prefs.nmeaPanelFields) View.VISIBLE else View.GONE
    }

    private fun renderNmea() {
        applyNmeaFieldVisibility()
        val wa = ui.windApparent?.takeIf { now - it.at < 8_000 }
        val wt = ui.windTrue?.takeIf { now - it.at < 8_000 }
        p.windRose.setWind(wa?.angleDeg, wa?.speedKnots, wt?.angleDeg, wt?.speedKnots)
        p.txtWindCaption.text = windCaption(wa, wt)

        val dash = "–"
        val g = ui.gps?.takeIf { it.fix && now - it.at < 10_000 }
        fun set(title: String, value: String?) {
            nmeaValues[title]?.text = value ?: dash
        }
        set("Vitesse fond", g?.sog?.let { String.format(Locale.FRANCE, "%.1f nd", it) })
        set("Route fond", g?.cog?.let { "$it°" })
        val info = headingInfo()
        set("Cap", info.degrees?.let { "$it°" })
        set("Vent apparent", fmtWind(wa))
        val trueText = fmtWind(wt)?.let { if (wt?.computed == true) "$it (calc.)" else it }
        set("Vent réel", trueText)
        set(
            "Température de l'eau",
            ui.waterTemp?.takeIf { now - ui.waterTempAt < 30_000 }
                ?.let { String.format(Locale.FRANCE, "%.1f °C", it) },
        )
        set(
            "Profondeur",
            ui.depthM?.takeIf { now - ui.depthAt < 30_000 }
                ?.let { String.format(Locale.FRANCE, "%.1f m", it) },
        )
        val g2 = ui.guidance
        val xteSide = when {
            g2 == null -> null
            g2.xteNm > 0.005 -> activity.getString(R.string.xte_side_right)
            g2.xteNm < -0.005 -> activity.getString(R.string.xte_side_left)
            else -> activity.getString(R.string.xte_side_on)
        }
        set(
            "Écart de route (XTE)",
            g2?.let { String.format(Locale.FRANCE, "%.2f NM", abs(it.xteNm)) + (xteSide?.let { s -> " $s" } ?: "") },
        )
        p.xteHighway.setXte(g2?.xteNm)
        val lat = g?.lat
        val lon = g?.lon
        set("Position", if (lat != null && lon != null) fmtLatLon(lat, lon) else null)
        val frame = ui.frame?.takeIf { now - ui.lastFrameAt < 5_000 }
        set(
            "Pilote",
            frame?.let {
                val side = when {
                    it.rudder > 0 -> "${it.rudder}° tribord"
                    it.rudder < 0 -> "${-it.rudder}° bâbord"
                    else -> "0°"
                }
                "${it.mode.label} · visé ${it.target}°\nbarre $side"
            },
        )
    }

    /** Légende courte du vent (angle et vitesse, apparent et réel) affichée à côté de la rose. */
    private fun windCaption(wa: WindData?, wt: WindData?): String {
        fun fmt(d: WindData?): String? {
            val a = d?.angleDeg
            val s = d?.speedKnots
            return if (a != null && s != null) "$a° " + String.format(Locale.FRANCE, "%.1f nd", s) else null
        }
        val a = fmt(wa)
        val t = fmt(wt)?.let { if (wt?.computed == true) "$it (calc.)" else it }
        return when {
            a == null && t == null -> "Aucun vent reçu"
            t == null -> "Apparent : $a"
            a == null -> "Réel : $t"
            else -> "Apparent : $a\nRéel : $t"
        }
    }

    // ------------------------------------------------------------------------------------------
    // Journal des trames
    // ------------------------------------------------------------------------------------------

    private fun showJournal() {
        val density = activity.resources.displayMetrics.density
        val pad = (16 * density).toInt()

        val log = TextView(activity).apply {
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        val raw = EditText(activity).apply {
            setText("\$STALK,86,11,01,FE")
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            hint = "Trame (checksum ajouté si absent)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(true)
        }
        val send = Button(activity).apply {
            text = "Envoyer la trame de test"
            setOnClickListener { vm.sendRaw(raw.text.toString()) }
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(log)
            addView(raw)
            addView(send)
        }
        val scroll = ScrollView(activity).apply { addView(content) }

        var job: Job? = null
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Journal des trames")
            .setView(scroll)
            .setPositiveButton("Fermer", null)
            .create()
        dialog.setOnDismissListener { job?.cancel() }
        dialog.show()

        job = activity.lifecycleScope.launch {
            combine(vm.rxTypes, vm.txLog) { rx, tx -> rx to tx }.collect { (rx, tx) ->
                val sb = StringBuilder()
                sb.append("Envoyé\n")
                if (tx.isEmpty()) sb.append("Rien envoyé pour l'instant.\n") else tx.forEach { sb.append(it).append('\n') }
                sb.append("\nReçu (dernière trame de chaque type)\n")
                if (rx.isEmpty()) sb.append("Rien reçu de la passerelle.\n") else rx.values.forEach { sb.append(it).append('\n') }
                sb.append("\nEnvoi d'une trame de test")
                log.text = sb.toString()
            }
        }
    }
}
