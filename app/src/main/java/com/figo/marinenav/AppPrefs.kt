package com.figo.marinenav

import android.content.Context

/**
 * Petit wrapper autour des SharedPreferences : source de position, connexion à la passerelle NMEA
 * (partagée entre la carte, le pilote ST2000 et l'affichage des données NMEA), paramètres du bateau
 * et réglages d'affichage du panneau pilote.
 */
class AppPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("marinenav_prefs", Context.MODE_PRIVATE)

    enum class Source { INTERNAL, GATEWAY }
    enum class Protocol { TCP, UDP }

    var source: Source
        get() = if (prefs.getString(KEY_SOURCE, "internal") == "gateway") Source.GATEWAY else Source.INTERNAL
        set(value) = prefs.edit()
            .putString(KEY_SOURCE, if (value == Source.GATEWAY) "gateway" else "internal")
            .apply()

    var gatewayHost: String
        get() = prefs.getString(KEY_HOST, "192.168.1.1") ?: "192.168.1.1"
        set(value) = prefs.edit().putString(KEY_HOST, value).apply()

    var gatewayPort: Int
        get() = prefs.getInt(KEY_PORT, 2000)
        set(value) = prefs.edit().putInt(KEY_PORT, value).apply()

    /** Port d'écoute du téléphone, utilisé seulement en UDP ; par défaut le même que le port de la passerelle. */
    var gatewayListenPort: Int
        get() = prefs.getInt(KEY_LISTEN_PORT, 0).takeIf { it in 1..65535 } ?: gatewayPort
        set(value) = prefs.edit().putInt(KEY_LISTEN_PORT, value).apply()

    var gatewayProtocol: Protocol
        get() = if (prefs.getString(KEY_PROTOCOL, "tcp") == "udp") Protocol.UDP else Protocol.TCP
        set(value) = prefs.edit()
            .putString(KEY_PROTOCOL, if (value == Protocol.TCP) "tcp" else "udp")
            .apply()

    // --- Paramètres bateau ---

    /** Icône du bateau affichée sur la carte (proue vers le haut, la rotation suit le cap). */
    enum class BoatIcon(val label: String, val drawable: Int) {
        SAIL("Voile (icône de base)", R.drawable.ic_boat_sail),
        SAILBOAT("Voilier", R.drawable.ic_boat_sailboat),
        MOTOR("Hors-bord", R.drawable.ic_boat_motor);
    }

    var boatIcon: BoatIcon
        get() = BoatIcon.values().firstOrNull { it.name == prefs.getString(KEY_BOAT_ICON, null) } ?: BoatIcon.SAIL
        set(value) = prefs.edit().putString(KEY_BOAT_ICON, value.name).apply()

    var boatName: String
        get() = prefs.getString(KEY_BOAT_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_BOAT_NAME, value).apply()

    var boatLengthM: Float
        get() = prefs.getFloat(KEY_BOAT_LENGTH, 0f)
        set(value) = prefs.edit().putFloat(KEY_BOAT_LENGTH, value).apply()

    var boatDraftM: Float
        get() = prefs.getFloat(KEY_BOAT_DRAFT, 0f)
        set(value) = prefs.edit().putFloat(KEY_BOAT_DRAFT, value).apply()

    /** Vitesse de croisière en nœuds, utilisée pour estimer la durée d'une route en préparation. */
    var cruisingSpeedKn: Float
        get() = prefs.getFloat(KEY_CRUISING_SPEED, 6f)
        set(value) = prefs.edit().putFloat(KEY_CRUISING_SPEED, value).apply()

    /**
     * Ordre de priorité des cartes MBTiles chargées, par nom de fichier (la 1ère de la liste est
     * prioritaire à l'affichage et pour le routage). Les noms sont séparés par un caractère qui
     * ne peut pas apparaître dans un nom de fichier Android, pour ne pas dépendre d'un séparateur
     * qu'un nom de carte pourrait contenir.
     */
    var chartOrder: List<String>
        get() = prefs.getString(KEY_CHART_ORDER, null)
            ?.split(ORDER_SEPARATOR)
            ?.filter { it.isNotEmpty() }
            ?: emptyList()
        set(value) = prefs.edit().putString(KEY_CHART_ORDER, value.joinToString(ORDER_SEPARATOR)).apply()

    // --- Éléments affichés dans le bandeau du mode navigation ---

    /** Un des 6 renseignements qu'on peut choisir d'afficher dans le bandeau navigation. */
    enum class NavField { SPEED, VMC_NEXT_WP, TIME_NEXT_WP, DIST_NEXT_WP, TIME_ARRIVAL, DIST_ARRIVAL, ETA_CLOCK }

    /** Lignes affichables dans le volet « Données NMEA » du panneau latéral. */
    enum class NmeaField {
        SPEED, COG, HEADING, WIND_APPARENT, WIND_TRUE, WATER_TEMP, DEPTH, XTE, POSITION, PILOT, WIND_ROSE;
    }

    /**
     * Lignes affichées dans le volet « Données NMEA » du panneau latéral, dans l'ordre choisi.
     * Par défaut : toutes les lignes (comportement d'avant ce réglage).
     */
    var nmeaPanelFields: List<NmeaField>
        get() {
            val saved = prefs.getString(KEY_NMEA_PANEL_FIELDS, null)
                ?.split(ORDER_SEPARATOR)
                ?.mapNotNull { name -> NmeaField.values().firstOrNull { it.name == name } }
            return if (saved.isNullOrEmpty()) NmeaField.values().toList() else saved
        }
        set(value) = prefs.edit()
            .putString(KEY_NMEA_PANEL_FIELDS, value.joinToString(ORDER_SEPARATOR) { it.name })
            .apply()

    /**
     * Jusqu'à 3 éléments à afficher dans le bandeau navigation, dans l'ordre choisi par
     * l'utilisateur. Par défaut : vitesse, distance avant arrivée, temps avant arrivée — ce que
     * montrait le bandeau avant que ce choix existe.
     */
    var navBannerFields: List<NavField>
        get() {
            val saved = prefs.getString(KEY_NAV_BANNER_FIELDS, null)
                ?.split(ORDER_SEPARATOR)
                ?.mapNotNull { name -> NavField.values().firstOrNull { it.name == name } }
            return if (saved.isNullOrEmpty()) {
                listOf(NavField.SPEED, NavField.DIST_ARRIVAL, NavField.TIME_ARRIVAL)
            } else {
                saved.take(3)
            }
        }
        set(value) = prefs.edit()
            .putString(KEY_NAV_BANNER_FIELDS, value.take(3).joinToString(ORDER_SEPARATOR) { it.name })
            .apply()

    // --- Panneau pilote / données NMEA ---

    /** Apparence de l'appli : suit le téléphone, clair ou sombre (s'applique à toute l'appli). */
    var themeMode: ThemeMode
        get() = ThemeMode.fromName(prefs.getString(KEY_THEME, null))
        set(value) = prefs.edit().putString(KEY_THEME, value.name).apply()

    /** Le panneau du pilote automatique est ouvert (réaffiché au prochain lancement). */
    var pilotPanelOpen: Boolean
        get() = prefs.getBoolean(KEY_PILOT_OPEN, false)
        set(value) = prefs.edit().putBoolean(KEY_PILOT_OPEN, value).apply()

    /** Le panneau des données NMEA est ouvert. */
    var nmeaPanelOpen: Boolean
        get() = prefs.getBoolean(KEY_NMEA_OPEN, false)
        set(value) = prefs.edit().putBoolean(KEY_NMEA_OPEN, value).apply()

    /** Messages de diagnostic (dernier envoi, état du pilote non partagé) sous les boutons. */
    var showLogs: Boolean
        get() = prefs.getBoolean(KEY_SHOW_LOGS, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_LOGS, value).apply()

    /** Boussole affichée (sinon le cap s'affiche en grands chiffres). */
    var showCompass: Boolean
        get() = prefs.getBoolean(KEY_SHOW_COMPASS, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_COMPASS, value).apply()

    /** Pastille de profondeur (sondeur) au-dessus du bouton GPS sur la carte. */
    var showDepthOnMap: Boolean
        get() = prefs.getBoolean(KEY_SHOW_DEPTH_ON_MAP, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_DEPTH_ON_MAP, value).apply()

    /** Taille de la boussole dans le bloc (1,0 = normale). */
    var compassScale: Float
        get() = prefs.getFloat(KEY_COMPASS_SCALE, 1f).coerceIn(0.5f, 1.4f)
        set(value) = prefs.edit().putFloat(KEY_COMPASS_SCALE, value.coerceIn(0.5f, 1.4f)).apply()

    /** Taille du bandeau de navigation (1,0 = normale). */
    var navBannerScale: Float
        get() = prefs.getFloat(KEY_NAV_BANNER_SCALE, 1f).coerceIn(0.7f, 2f)
        set(value) = prefs.edit().putFloat(KEY_NAV_BANNER_SCALE, value.coerceIn(0.7f, 2f)).apply()

    /** Échelle des icônes dessinées sur la carte (bateau, waypoints, cibles AIS, ancre, MOB) : 0.5–2.0. */
    var mapIconScale: Float
        get() = prefs.getFloat(KEY_MAP_ICON_SCALE, 1f).coerceIn(0.5f, 2f)
        set(value) = prefs.edit().putFloat(KEY_MAP_ICON_SCALE, value.coerceIn(0.5f, 2f)).apply()

    /** Taille de tout le bloc d'instruments du pilote (1,0 = normale). */
    var blockScale: Float
        get() = prefs.getFloat(KEY_BLOCK_SCALE, 1f).coerceIn(0.7f, 1.5f)
        set(value) = prefs.edit().putFloat(KEY_BLOCK_SCALE, value.coerceIn(0.7f, 1.5f)).apply()

    /** Part de l'écran occupée par le panneau en paysage (largeur) et en portrait (hauteur), réglée en faisant glisser la séparation. */
    var panelFractionLand: Float
        get() = prefs.getFloat(KEY_PANEL_FRAC_LAND, 0.45f).coerceIn(0.25f, 0.70f)
        set(value) = prefs.edit().putFloat(KEY_PANEL_FRAC_LAND, value.coerceIn(0.25f, 0.70f)).apply()

    var panelFractionPort: Float
        get() = prefs.getFloat(KEY_PANEL_FRAC_PORT, 0.55f).coerceIn(0.20f, 0.75f)
        set(value) = prefs.edit().putFloat(KEY_PANEL_FRAC_PORT, value.coerceIn(0.20f, 0.75f)).apply()

    /** Synchronisation avec la montre Garmin (PiloteWatch), désactivée par défaut. */
    var garminEnabled: Boolean
        get() = prefs.getBoolean(KEY_GARMIN, false)
        set(value) = prefs.edit().putBoolean(KEY_GARMIN, value).apply()

    /** L'écran reste allumé en permanence pendant que l'appli est ouverte (réglage). */
    var keepScreenOn: Boolean
        get() = prefs.getBoolean(KEY_KEEP_SCREEN_ON, false)
        set(value) = prefs.edit().putBoolean(KEY_KEEP_SCREEN_ON, value).apply()

    // Alarme de mouillage : alerte SMS + e-mail si le bateau sort du rayon choisi
    // (le rayon, lui, est choisi au moment de démarrer la surveillance).
    var anchorSmsEnabled: Boolean
        get() = prefs.getBoolean(KEY_ANCHOR_SMS, false)
        set(value) = prefs.edit().putBoolean(KEY_ANCHOR_SMS, value).apply()

    /** Alarme sonore (sonnerie + vibration) du téléphone quand l'alarme de mouillage se déclenche. */
    var anchorAlarmSoundEnabled: Boolean
        get() = prefs.getBoolean(KEY_ANCHOR_ALARM_SOUND, true)
        set(value) = prefs.edit().putBoolean(KEY_ANCHOR_ALARM_SOUND, value).apply()

    var anchorSmsNumber: String
        get() = prefs.getString(KEY_ANCHOR_SMS_NUMBER, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ANCHOR_SMS_NUMBER, value).apply()

    var anchorEmailEnabled: Boolean
        get() = prefs.getBoolean(KEY_ANCHOR_EMAIL, false)
        set(value) = prefs.edit().putBoolean(KEY_ANCHOR_EMAIL, value).apply()

    var anchorEmailTo: String
        get() = prefs.getString(KEY_ANCHOR_EMAIL_TO, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ANCHOR_EMAIL_TO, value).apply()

    var anchorSmtpHost: String
        get() = prefs.getString(KEY_ANCHOR_SMTP_HOST, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ANCHOR_SMTP_HOST, value).apply()

    var anchorSmtpPort: Int
        get() = prefs.getInt(KEY_ANCHOR_SMTP_PORT, 587)
        set(value) = prefs.edit().putInt(KEY_ANCHOR_SMTP_PORT, value).apply()

    var anchorSmtpUser: String
        get() = prefs.getString(KEY_ANCHOR_SMTP_USER, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ANCHOR_SMTP_USER, value).apply()

    var anchorSmtpPass: String
        get() = prefs.getString(KEY_ANCHOR_SMTP_PASS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ANCHOR_SMTP_PASS, value).apply()

    // Derniers choix de l'alarme de mouillage (mémorisés pour la prochaine activation).
    var anchorLastRadius: Int
        get() = prefs.getInt(KEY_ANCHOR_LAST_RADIUS, 60)
        set(value) = prefs.edit().putInt(KEY_ANCHOR_LAST_RADIUS, value).apply()

    var anchorLastGrace: Int
        get() = prefs.getInt(KEY_ANCHOR_LAST_GRACE, 5)
        set(value) = prefs.edit().putInt(KEY_ANCHOR_LAST_GRACE, value).apply()

    // --- MOB (Man Over Board) ---

    /** MOB automatique activé : perte du périphérique Bluetooth choisi déclenche un MOB après le délai. */
    var mobAutoEnabled: Boolean
        get() = prefs.getBoolean(KEY_MOB_AUTO, false)
        set(value) = prefs.edit().putBoolean(KEY_MOB_AUTO, value).apply()

    /** Adresse MAC du périphérique Bluetooth surveillé pour le MOB auto (vide = aucun). */
    var mobBtAddress: String
        get() = prefs.getString(KEY_MOB_BT_ADDRESS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_MOB_BT_ADDRESS, value).apply()

    /** Nom lisible du périphérique Bluetooth surveillé (pour l'affichage dans les réglages). */
    var mobBtName: String
        get() = prefs.getString(KEY_MOB_BT_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_MOB_BT_NAME, value).apply()

    /** Délai en secondes entre la perte du périphérique Bluetooth et le déclenchement du MOB auto. */
    var mobAutoDelaySec: Int
        get() = prefs.getInt(KEY_MOB_AUTO_DELAY, 30).coerceIn(5, 300)
        set(value) = prefs.edit().putInt(KEY_MOB_AUTO_DELAY, value.coerceIn(5, 300)).apply()

    /** Alarme sonore déclenchée à chaque MOB (sonnerie d'alarme en boucle jusqu'à annulation). */
    var mobAlarmSoundEnabled: Boolean
        get() = prefs.getBoolean(KEY_MOB_ALARM_SOUND, true)
        set(value) = prefs.edit().putBoolean(KEY_MOB_ALARM_SOUND, value).apply()

    /** SMS de détresse avec la position GPS envoyé automatiquement à chaque MOB. */
    var mobSmsEnabled: Boolean
        get() = prefs.getBoolean(KEY_MOB_SMS, false)
        set(value) = prefs.edit().putBoolean(KEY_MOB_SMS, value).apply()

    /** Numéro destinataire du SMS de détresse MOB. */
    var mobSmsNumber: String
        get() = prefs.getString(KEY_MOB_SMS_NUMBER, "") ?: ""
        set(value) = prefs.edit().putString(KEY_MOB_SMS_NUMBER, value).apply()

    // --- Dernière position connue (pour ouvrir la carte au bon endroit au démarrage) ---

    /** Dernier point GPS connu, mémorisé à la fermeture de la carte. NaN = aucun. */
    var lastKnownLatitude: Double
        get() = prefs.getString(KEY_LAST_LAT, null)?.toDoubleOrNull() ?: Double.NaN
        set(value) = prefs.edit().putString(KEY_LAST_LAT, value.toString()).apply()

    var lastKnownLongitude: Double
        get() = prefs.getString(KEY_LAST_LON, null)?.toDoubleOrNull() ?: Double.NaN
        set(value) = prefs.edit().putString(KEY_LAST_LON, value.toString()).apply()

    /** Dernier niveau de zoom de la carte (0 = jamais mémorisé). */
    var lastKnownZoom: Double
        get() = prefs.getFloat(KEY_LAST_ZOOM, 0f).toDouble()
        set(value) = prefs.edit().putFloat(KEY_LAST_ZOOM, value.toFloat()).apply()

    companion object {
        private const val KEY_PANEL_FRAC_LAND = "panel_fraction_land"
        private const val KEY_PANEL_FRAC_PORT = "panel_fraction_port"
        private const val KEY_LISTEN_PORT = "gateway_listen_port"
        private const val KEY_THEME = "theme_mode"
        private const val KEY_PILOT_OPEN = "pilot_panel_open"
        private const val KEY_NMEA_OPEN = "nmea_panel_open"
        private const val KEY_SHOW_LOGS = "pilot_show_logs"
        private const val KEY_SHOW_COMPASS = "pilot_show_compass"
        private const val KEY_SHOW_DEPTH_ON_MAP = "show_depth_on_map"
        private const val KEY_COMPASS_SCALE = "pilot_compass_scale"
        private const val KEY_NAV_BANNER_SCALE = "nav_banner_scale"
        private const val KEY_MAP_ICON_SCALE = "map_icon_scale"
        private const val KEY_BLOCK_SCALE = "pilot_block_scale"
        private const val KEY_GARMIN = "garmin_enabled"
        private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
        private const val KEY_ANCHOR_SMS = "anchor_sms"
        private const val KEY_ANCHOR_ALARM_SOUND = "anchor_alarm_sound"
        private const val KEY_ANCHOR_SMS_NUMBER = "anchor_sms_number"
        private const val KEY_ANCHOR_EMAIL = "anchor_email"
        private const val KEY_ANCHOR_EMAIL_TO = "anchor_email_to"
        private const val KEY_ANCHOR_SMTP_HOST = "anchor_smtp_host"
        private const val KEY_ANCHOR_SMTP_PORT = "anchor_smtp_port"
        private const val KEY_ANCHOR_SMTP_USER = "anchor_smtp_user"
        private const val KEY_ANCHOR_SMTP_PASS = "anchor_smtp_pass"
        private const val KEY_ANCHOR_LAST_RADIUS = "anchor_last_radius"
        private const val KEY_ANCHOR_LAST_GRACE = "anchor_last_grace"
        private const val KEY_LAST_LAT = "last_known_lat"
        private const val KEY_LAST_LON = "last_known_lon"
        private const val KEY_LAST_ZOOM = "last_known_zoom"
        private const val ORDER_SEPARATOR = "\u0001"
        private const val KEY_CHART_ORDER = "chart_order"
        private const val KEY_NMEA_PANEL_FIELDS = "nmea_panel_fields"
        private const val KEY_NAV_BANNER_FIELDS = "nav_banner_fields"
        private const val KEY_SOURCE = "position_source"
        private const val KEY_HOST = "gateway_host"
        private const val KEY_PORT = "gateway_port"
        private const val KEY_PROTOCOL = "gateway_protocol"
        private const val KEY_BOAT_ICON = "boat_icon"
        private const val KEY_BOAT_NAME = "boat_name"
        private const val KEY_BOAT_LENGTH = "boat_length_m"
        private const val KEY_BOAT_DRAFT = "boat_draft_m"
        private const val KEY_CRUISING_SPEED = "cruising_speed_kn"
        private const val KEY_MOB_AUTO = "mob_auto_enabled"
        private const val KEY_MOB_BT_ADDRESS = "mob_bt_address"
        private const val KEY_MOB_BT_NAME = "mob_bt_name"
        private const val KEY_MOB_AUTO_DELAY = "mob_auto_delay_sec"
        private const val KEY_MOB_ALARM_SOUND = "mob_alarm_sound"
        private const val KEY_MOB_SMS = "mob_sms_enabled"
        private const val KEY_MOB_SMS_NUMBER = "mob_sms_number"
    }
}
