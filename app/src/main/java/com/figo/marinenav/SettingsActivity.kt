package com.figo.marinenav

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.util.GeoPoint
import com.figo.marinenav.databinding.ActivitySettingsBinding
import com.figo.marinenav.databinding.ActivitySettingsMenuBinding

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var prefs: AppPrefs

    companion object {
        const val EXTRA_SECTION = "section"
        const val SECTION_CHARTS = "charts"
        const val SECTION_BOAT = "boat"
        const val SECTION_GATEWAY = "gateway"
        const val SECTION_DISPLAY = "display"
        const val SECTION_WATCH = "watch"
        const val SECTION_ANCHOR = "anchor"
        const val SECTION_MOB = "mob"
    }

    // Demande l'autorisation Bluetooth (Android 12+) si besoin, puis ouvre le choix du périphérique.
    private val requestBtPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                result[Manifest.permission.BLUETOOTH_CONNECT] == true
            } else {
                result[Manifest.permission.BLUETOOTH] == true
            }
            if (granted) showMobDevicePicker() else Toast.makeText(
                this, getString(R.string.settings_mob_bt_permission_needed), Toast.LENGTH_LONG
            ).show()
        }

    // Sélection multiple : on peut charger plusieurs cartes MBTiles d'un coup, par ex. une carte
    // détaillée d'un mouillage posée sur une carte plus large qui couvre le reste de la zone.
    private val pickMbtilesFiles =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
            if (uris.isEmpty()) return@registerForActivityResult
            binding.btnLoadChart.isEnabled = false
            binding.btnLoadChart.text = getString(R.string.chart_loading)
            lifecycleScope.launch(Dispatchers.Default) {
                var ok = 0
                uris.forEach { uri -> if (ChartStore.addFrom(this@SettingsActivity, uri) != null) ok++ }
                withContext(Dispatchers.Main) {
                    binding.btnLoadChart.isEnabled = true
                    binding.btnLoadChart.text = getString(R.string.btn_load_chart)
                    val message = if (ok > 0) R.string.settings_chart_saved else R.string.chart_load_error
                    Toast.makeText(this@SettingsActivity, getString(message), Toast.LENGTH_SHORT).show()
                    refreshChartList()
                }
            }
        }

    // Échange GPX de waypoints + routes entre deux installations de l'appli (Réglages > Carte marine) :
    // export via « créer un document », import via « ouvrir un document » (SAF) — le fichier passe
    // par n'importe quel emplacement partagé (Téléchargements, carte SD, cloud, USB).
    private val exportGpxFile =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/gpx+xml")) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            val wps = WaypointStore.list(this).map { GpxPoint(it.point.latitude, it.point.longitude, it.name) }
            val routes = RouteStore.list(this).map { name ->
                GpxRoute(name, RouteStore.load(this, name).map { GpxPoint(it.point.latitude, it.point.longitude, it.name) })
            }
            val tracks = TrackStore.list(this).map { t ->
                val parsed = try { GpxExchange.parse(t.file.readText()).tracks.firstOrNull() } catch (e: Exception) { null }
                val pts = parsed?.points?.takeIf { it.isNotEmpty() }
                    ?: TrackStore.points(t.file).map { GpxTrackPoint(it.latitude, it.longitude, null) }
                GpxTrack(t.name, pts)
            }.filter { it.points.size >= 2 }
            if (wps.isEmpty() && routes.isEmpty() && tracks.isEmpty()) {
                Toast.makeText(this, getString(R.string.gpx_nothing_to_export), Toast.LENGTH_LONG).show()
                return@registerForActivityResult
            }
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(GpxExchange.build(wps, routes, tracks).toByteArray(Charsets.UTF_8))
                } ?: throw java.io.IOException("écriture impossible")
                Toast.makeText(this, getString(R.string.gpx_exported_fmt, wps.size, routes.size, tracks.size), Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(this, getString(R.string.gpx_export_error), Toast.LENGTH_LONG).show()
            }
        }

    private val importGpxFile =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            try {
                if (uriSize(uri) > 10L * 1024 * 1024) throw java.io.IOException("fichier trop gros")
                val text = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: throw java.io.IOException("lecture impossible")
                val data = GpxExchange.parse(text)
                if (data.waypoints.isEmpty() && data.routes.isEmpty() && data.tracks.isEmpty()) {
                    Toast.makeText(this, getString(R.string.gpx_import_no_data), Toast.LENGTH_LONG).show()
                    return@registerForActivityResult
                }
                // Même nom = mise à jour : c'est le comportement de synchro voulu entre deux applis.
                data.waypoints.forEach { WaypointStore.save(this, it.name, GeoPoint(it.lat, it.lon)) }
                data.routes.forEach { r ->
                    RouteStore.save(this, r.name, r.points.map { GeoPoint(it.lat, it.lon) }, r.points.map { it.name })
                }
                data.tracks.forEach { t -> TrackStore.save(this, t.name, t.points) }
                Toast.makeText(this, getString(R.string.gpx_imported_fmt, data.waypoints.size, data.routes.size, data.tracks.size), Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(this, getString(R.string.gpx_import_error), Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Sans extra : menu des catégories de réglages ; chaque bouton rouvre cette même
        // activité avec la section demandée.
        val section = intent.getStringExtra(EXTRA_SECTION)
        if (section == null) {
            val menu = ActivitySettingsMenuBinding.inflate(layoutInflater)
            setContentView(menu.root)
            title = getString(R.string.menu_settings)
            fun open(key: String) {
                startActivity(Intent(this, SettingsActivity::class.java).putExtra(EXTRA_SECTION, key))
            }
            menu.btnSectionCharts.setOnClickListener { open(SECTION_CHARTS) }
            menu.btnSectionBoat.setOnClickListener { open(SECTION_BOAT) }
            menu.btnSectionGateway.setOnClickListener { open(SECTION_GATEWAY) }
            menu.btnSectionDisplay.setOnClickListener { open(SECTION_DISPLAY) }
            menu.btnSectionWatch.setOnClickListener { open(SECTION_WATCH) }
            menu.btnSectionAnchor.setOnClickListener { open(SECTION_ANCHOR) }
            menu.btnSectionMob.setOnClickListener { open(SECTION_MOB) }
            return
        }

        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        title = getString(
            when (section) {
                SECTION_CHARTS -> R.string.settings_chart_title
                SECTION_BOAT -> R.string.settings_boat_title
                SECTION_GATEWAY -> R.string.settings_section_gateway
                SECTION_DISPLAY -> R.string.settings_display_title
                SECTION_WATCH -> R.string.settings_garmin_title
                SECTION_ANCHOR -> R.string.settings_anchor_title
                SECTION_MOB -> R.string.settings_mob_title
                else -> R.string.menu_settings
            }
        )
        // Une seule section visible : les autres sont masquées. Elles ont été réinitialisées
        // depuis les préférences, donc « Enregistrer » les réécrit à l'identique (aucun risque).
        val sectionViews = listOf(
            SECTION_CHARTS to binding.sectionCharts,
            SECTION_BOAT to binding.sectionBoat,
            SECTION_GATEWAY to binding.sectionGateway,
            SECTION_DISPLAY to binding.sectionDisplay,
            SECTION_WATCH to binding.sectionWatch,
            SECTION_ANCHOR to binding.sectionAnchor,
            SECTION_MOB to binding.sectionMob,
        )
        sectionViews.forEach { (key, view) ->
            view.visibility = if (key == section) View.VISIBLE else View.GONE
        }

        prefs = AppPrefs(this)

        binding.btnLoadChart.setOnClickListener {
            pickMbtilesFiles.launch(arrayOf("*/*"))
        }
        binding.btnExportGpx.setOnClickListener { exportGpxFile.launch(GpxExchange.fileName()) }
        binding.btnImportGpx.setOnClickListener {
            importGpxFile.launch(arrayOf("application/gpx+xml", "application/gpg", "text/xml", "application/xml", "*/*"))
        }
        refreshChartList()

        if (prefs.source == AppPrefs.Source.GATEWAY) {
            binding.radioSourceGateway.isChecked = true
        } else {
            binding.radioSourceInternal.isChecked = true
        }
        binding.editHost.setText(prefs.gatewayHost)
        binding.editPort.setText(prefs.gatewayPort.toString())
        if (prefs.gatewayProtocol == AppPrefs.Protocol.TCP) {
            binding.radioProtocolTcp.isChecked = true
        } else {
            binding.radioProtocolUdp.isChecked = true
        }

        val stored = prefs.gatewayListenPort
        if (stored != prefs.gatewayPort) binding.editListenPort.setText(stored.toString())

        when (prefs.themeMode) {
            ThemeMode.SYSTEM -> binding.radioThemeSystem.isChecked = true
            ThemeMode.LIGHT -> binding.radioThemeLight.isChecked = true
            ThemeMode.DARK -> binding.radioThemeDark.isChecked = true
        }
        binding.checkShowCompass.isChecked = prefs.showCompass
        binding.checkShowDepthOnMap.isChecked = prefs.showDepthOnMap
        binding.checkKeepScreenOn.isChecked = prefs.keepScreenOn
        binding.checkShowLogs.isChecked = prefs.showLogs
        binding.checkGarmin.isChecked = prefs.garminEnabled
        binding.checkMobAuto.isChecked = prefs.mobAutoEnabled
        binding.checkMobAlarmSound.isChecked = prefs.mobAlarmSoundEnabled
        binding.checkMobSms.isChecked = prefs.mobSmsEnabled
        binding.editMobSmsNumber.setText(prefs.mobSmsNumber)
        refreshMobDeviceLabel()
        setupMobDelaySeekBar()
        binding.btnMobBtChoose.setOnClickListener {
            val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                arrayOf(Manifest.permission.BLUETOOTH)
            }
            if (needed.all {
                    androidx.core.content.ContextCompat.checkSelfPermission(this, it) ==
                        PackageManager.PERMISSION_GRANTED
                }) {
                showMobDevicePicker()
            } else {
                requestBtPermission.launch(needed)
            }
        }
        binding.checkAnchorSms.isChecked = prefs.anchorSmsEnabled
        binding.checkAnchorAlarmSound.isChecked = prefs.anchorAlarmSoundEnabled
        binding.editAnchorSmsNumber.setText(prefs.anchorSmsNumber)
        binding.checkAnchorEmail.isChecked = prefs.anchorEmailEnabled
        binding.editAnchorEmailTo.setText(prefs.anchorEmailTo)
        binding.editSmtpHost.setText(prefs.anchorSmtpHost)
        binding.editSmtpPort.setText(prefs.anchorSmtpPort.toString())
        binding.editSmtpUser.setText(prefs.anchorSmtpUser)
        binding.editSmtpPass.setText(prefs.anchorSmtpPass)
        setupScaleSeekBars()

        binding.editBoatName.setText(prefs.boatName)
        if (prefs.boatLengthM > 0f) binding.editBoatLength.setText(prefs.boatLengthM.toString())
        if (prefs.boatDraftM > 0f) binding.editBoatDraft.setText(prefs.boatDraftM.toString())
        binding.editCruisingSpeed.setText(prefs.cruisingSpeedKn.toString())
        when (prefs.boatIcon) {
            AppPrefs.BoatIcon.SAIL -> binding.radioBoatIconSail.isChecked = true
            AppPrefs.BoatIcon.SAILBOAT -> binding.radioBoatIconSailboat.isChecked = true
            AppPrefs.BoatIcon.MOTOR -> binding.radioBoatIconMotor.isChecked = true
        }
        setupNavFieldCheckboxes()
        setupNmeaFieldCheckboxes()

        binding.btnSave.setOnClickListener {
            prefs.source = if (binding.radioSourceGateway.isChecked)
                AppPrefs.Source.GATEWAY else AppPrefs.Source.INTERNAL
            binding.editHost.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                prefs.gatewayHost = it
            }
            binding.editPort.text?.toString()?.trim()?.toIntOrNull()?.let {
                prefs.gatewayPort = it
            }
            prefs.gatewayProtocol = if (binding.radioProtocolTcp.isChecked)
                AppPrefs.Protocol.TCP else AppPrefs.Protocol.UDP

            // Vide = même port que la passerelle (enregistré à 0).
            prefs.gatewayListenPort = binding.editListenPort.text?.toString()?.trim()
                ?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 0

            prefs.themeMode = when {
                binding.radioThemeLight.isChecked -> ThemeMode.LIGHT
                binding.radioThemeDark.isChecked -> ThemeMode.DARK
                else -> ThemeMode.SYSTEM
            }
            prefs.showCompass = binding.checkShowCompass.isChecked
            prefs.showDepthOnMap = binding.checkShowDepthOnMap.isChecked
            prefs.keepScreenOn = binding.checkKeepScreenOn.isChecked
            prefs.showLogs = binding.checkShowLogs.isChecked
            prefs.garminEnabled = binding.checkGarmin.isChecked
            prefs.mobAutoEnabled = binding.checkMobAuto.isChecked
            prefs.mobAlarmSoundEnabled = binding.checkMobAlarmSound.isChecked
            prefs.mobSmsEnabled = binding.checkMobSms.isChecked
            prefs.mobSmsNumber = binding.editMobSmsNumber.text?.toString()?.trim() ?: ""
            prefs.mobAutoDelaySec = 5 + binding.seekMobDelay.progress * 5
            prefs.anchorSmsEnabled = binding.checkAnchorSms.isChecked
            prefs.anchorAlarmSoundEnabled = binding.checkAnchorAlarmSound.isChecked
            prefs.anchorSmsNumber = binding.editAnchorSmsNumber.text?.toString()?.trim() ?: ""
            prefs.anchorEmailEnabled = binding.checkAnchorEmail.isChecked
            prefs.anchorEmailTo = binding.editAnchorEmailTo.text?.toString()?.trim() ?: ""
            prefs.anchorSmtpHost = binding.editSmtpHost.text?.toString()?.trim() ?: ""
            prefs.anchorSmtpPort = binding.editSmtpPort.text?.toString()?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 587
            prefs.anchorSmtpUser = binding.editSmtpUser.text?.toString()?.trim() ?: ""
            prefs.anchorSmtpPass = binding.editSmtpPass.text?.toString() ?: ""
            prefs.blockScale = 0.7f + binding.seekBlockScale.progress / 100f
            prefs.compassScale = 0.5f + binding.seekCompassScale.progress / 100f
            prefs.navBannerScale = 0.7f + binding.seekNavBannerScale.progress / 100f
            prefs.mapIconScale = 0.5f + binding.seekMapIconScale.progress / 100f

            prefs.boatName = binding.editBoatName.text?.toString()?.trim() ?: ""
            binding.editBoatLength.text?.toString()?.trim()?.toFloatOrNull()?.let {
                prefs.boatLengthM = it
            }
            binding.editBoatDraft.text?.toString()?.trim()?.toFloatOrNull()?.let {
                prefs.boatDraftM = it
            }
            binding.editCruisingSpeed.text?.toString()?.trim()?.toFloatOrNull()?.let {
                prefs.cruisingSpeedKn = it
            }
            prefs.boatIcon = when {
                binding.radioBoatIconSailboat.isChecked -> AppPrefs.BoatIcon.SAILBOAT
                binding.radioBoatIconMotor.isChecked -> AppPrefs.BoatIcon.MOTOR
                else -> AppPrefs.BoatIcon.SAIL
            }
            prefs.navBannerFields = navFieldCheckboxPairs().filter { it.first.isChecked }.map { it.second }
            prefs.nmeaPanelFields = nmeaFieldCheckboxPairs().filter { it.first.isChecked }.map { it.second }
            finish()
        }
    }

    /** Libellé du périphérique Bluetooth surveillé pour le MOB auto (nom + état de connexion). */
    private fun refreshMobDeviceLabel() {
        val name = prefs.mobBtName
        val address = prefs.mobBtAddress
        binding.txtMobBtDevice.text = when {
            address.isEmpty() -> getString(R.string.settings_mob_bt_none)
            else -> {
                val state = if (mobDeviceConnected(address)) {
                    getString(R.string.settings_mob_bt_connected)
                } else {
                    getString(R.string.settings_mob_bt_disconnected)
                }
                "$name ($address) — $state"
            }
        }
    }

    private fun mobDeviceConnected(address: String): Boolean {
        val bt = android.bluetooth.BluetoothAdapter.getDefaultAdapter() ?: return false
        return try {
            val device = bt.getRemoteDevice(address)
            val m = android.bluetooth.BluetoothDevice::class.java.getMethod("isConnected")
            m.invoke(device) as? Boolean ?: false
        } catch (e: Exception) {
            false
        }
    }

    /** Liste les périphériques Bluetooth appairés et mémorise le choix dans les préférences. */
    private fun showMobDevicePicker() {
        val devices = MobManager.bondedDevices(this)
        if (devices.isEmpty()) {
            Toast.makeText(this, getString(R.string.settings_mob_bt_none), Toast.LENGTH_LONG).show()
            return
        }
        val labels = devices.map { it.first }.toTypedArray()
        val current = prefs.mobBtAddress
        val checked = devices.indexOfFirst { it.second == current }.takeIf { it >= 0 } ?: -1
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.settings_mob_bt_device)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                prefs.mobBtAddress = devices[which].second
                prefs.mobBtName = devices[which].first
                refreshMobDeviceLabel()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Curseur du délai avant MOB auto : 5 s à 280 s par pas de 5 s. */
    private fun setupMobDelaySeekBar() {
        binding.seekMobDelay.progress = ((prefs.mobAutoDelaySec - 5) / 5).coerceIn(0, binding.seekMobDelay.max)
        binding.txtMobDelay.text = getString(R.string.settings_mob_delay, 5 + binding.seekMobDelay.progress * 5)
        binding.seekMobDelay.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.txtMobDelay.text = getString(R.string.settings_mob_delay, 5 + progress * 5)
            }

            override fun onStartTrackingTouch(bar: SeekBar?) {}

            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
    }

    /** Curseurs de taille du bloc pilote (70-150 %) et de la boussole (50-140 %), avec leur valeur en clair. */
    private fun setupScaleSeekBars() {
        fun bind(seek: SeekBar, label: TextView, base: Float, current: Float, formatRes: Int) {
            seek.progress = Math.round((current - base) * 100f).coerceIn(0, seek.max)
            label.text = getString(formatRes, Math.round((base + seek.progress / 100f) * 100f))
            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    label.text = getString(formatRes, Math.round((base + progress / 100f) * 100f))
                }

                override fun onStartTrackingTouch(bar: SeekBar?) {}

                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }
        bind(binding.seekBlockScale, binding.txtBlockScale, 0.7f, prefs.blockScale, R.string.settings_block_scale_fmt)
        bind(binding.seekCompassScale, binding.txtCompassScale, 0.5f, prefs.compassScale, R.string.settings_compass_scale_fmt)
        bind(binding.seekNavBannerScale, binding.txtNavBannerScale, 0.7f, prefs.navBannerScale, R.string.settings_nav_banner_scale_fmt)
        bind(binding.seekMapIconScale, binding.txtMapIconScale, 0.5f, prefs.mapIconScale, R.string.settings_map_icon_scale_fmt)
    }

    /**
     * Les 6 cases à cocher du bandeau navigation, dans le même ordre que les CheckBox du layout
     * (et donc que [AppPrefs.NavField]) : c'est cet ordre qui détermine l'ordre d'affichage dans
     * le bandeau une fois les cases sauvegardées.
     */
    /** Les 11 cases du volet NMEA, dans le même ordre que les valeurs de AppPrefs.NmeaField. */
    private fun setupNmeaFieldCheckboxes() {
        val selected = prefs.nmeaPanelFields.toSet()
        nmeaFieldCheckboxPairs().forEach { (box, field) -> box.isChecked = field in selected }
    }

    private fun nmeaFieldCheckboxPairs(): List<Pair<CheckBox, AppPrefs.NmeaField>> = listOf(
        binding.checkNmeaSpeed to AppPrefs.NmeaField.SPEED,
        binding.checkNmeaCog to AppPrefs.NmeaField.COG,
        binding.checkNmeaHeading to AppPrefs.NmeaField.HEADING,
        binding.checkNmeaWindApparent to AppPrefs.NmeaField.WIND_APPARENT,
        binding.checkNmeaWindTrue to AppPrefs.NmeaField.WIND_TRUE,
        binding.checkNmeaWaterTemp to AppPrefs.NmeaField.WATER_TEMP,
        binding.checkNmeaDepth to AppPrefs.NmeaField.DEPTH,
        binding.checkNmeaXte to AppPrefs.NmeaField.XTE,
        binding.checkNmeaPosition to AppPrefs.NmeaField.POSITION,
        binding.checkNmeaPilot to AppPrefs.NmeaField.PILOT,
        binding.checkNmeaWindRose to AppPrefs.NmeaField.WIND_ROSE,
    )

    private fun navFieldCheckboxPairs(): List<Pair<CheckBox, AppPrefs.NavField>> = listOf(
        binding.checkNavFieldSpeed to AppPrefs.NavField.SPEED,
        binding.checkNavFieldVmc to AppPrefs.NavField.VMC_NEXT_WP,
        binding.checkNavFieldTimeNextWp to AppPrefs.NavField.TIME_NEXT_WP,
        binding.checkNavFieldDistNextWp to AppPrefs.NavField.DIST_NEXT_WP,
        binding.checkNavFieldTimeArrival to AppPrefs.NavField.TIME_ARRIVAL,
        binding.checkNavFieldDistArrival to AppPrefs.NavField.DIST_ARRIVAL,
        binding.checkNavFieldEtaClock to AppPrefs.NavField.ETA_CLOCK
    )

    /**
     * Pré-coche les cases déjà choisies, et limite la sélection à 3 éléments maximum (et 1
     * minimum) en repoussant tout de suite un choix qui dépasserait cette limite, avec un petit
     * message d'explication.
     */
    private fun setupNavFieldCheckboxes() {
        val pairs = navFieldCheckboxPairs()
        val current = prefs.navBannerFields
        pairs.forEach { (box, field) -> box.isChecked = field in current }

        pairs.forEach { (box, _) ->
            box.setOnCheckedChangeListener { button, isChecked ->
                val checkedCount = pairs.count { it.first.isChecked }
                when {
                    isChecked && checkedCount > 3 -> {
                        button.isChecked = false
                        Toast.makeText(this, getString(R.string.settings_nav_fields_max_reached), Toast.LENGTH_SHORT).show()
                    }
                    !isChecked && checkedCount == 0 -> {
                        button.isChecked = true
                        Toast.makeText(this, getString(R.string.settings_nav_fields_min_reached), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    /** Taille du fichier derrière une Uri SAF (-1 si inconnue) : garde-fou avant de lire un GPX. */
    private fun uriSize(uri: Uri): Long = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
        } ?: -1L
    } catch (e: Exception) {
        -1L
    }

    /** Reconstruit la liste des cartes chargées affichée sous le bouton "Charger une carte". */
    private fun refreshChartList() {
        val container = binding.chartListContainer
        container.removeAllViews()
        val charts = ChartStore.list(this)

        if (charts.isEmpty()) {
            container.addView(TextView(this).apply {
                text = getString(R.string.settings_chart_list_empty)
                textSize = 13f
                alpha = 0.7f
            })
            return
        }

        val density = resources.displayMetrics.density
        charts.forEachIndexed { index, file ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (4 * density).toInt(), 0, (4 * density).toInt())
            }

            val label = TextView(this).apply {
                // La 1ère carte de la liste est signalée : c'est elle qui est prioritaire.
                text = if (index == 0) "★ ${file.name}" else file.name
                textSize = 14f
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(label)

            if (index > 0) {
                row.addView(Button(this).apply {
                    text = "↑"
                    contentDescription = getString(R.string.settings_chart_move_up)
                    minWidth = 0
                    minimumWidth = 0
                    setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
                    setOnClickListener {
                        ChartStore.moveUp(this@SettingsActivity, file)
                        refreshChartList()
                    }
                })
            }

            row.addView(Button(this).apply {
                text = getString(R.string.action_delete)
                setOnClickListener {
                    ChartStore.remove(this@SettingsActivity, file)
                    Toast.makeText(
                        this@SettingsActivity,
                        getString(R.string.settings_chart_removed_fmt, file.name),
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshChartList()
                }
            })

            container.addView(row)
        }
    }
}
