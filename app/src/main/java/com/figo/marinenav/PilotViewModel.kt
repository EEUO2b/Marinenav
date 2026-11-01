package com.figo.marinenav

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

enum class Link { CONNECTING, CONNECTED, DISCONNECTED }

data class UiState(
    val host: String,
    val port: Int,
    val protocol: AppPrefs.Protocol,
    /** Port local d'écoute, utilisé seulement en UDP. */
    val listenPort: Int,
    val link: Link = Link.DISCONNECTED,
    val frame: PilotFrame? = null,
    val lastFrameAt: Long = 0L,
    val lastRx: String = "",
    val lastTx: String = "",
    val error: String? = null,
    /** Meilleur cap disponible (compas du pilote ou NMEA) et son origine. */
    val compass: Int? = null,
    val compassKind: CompassKind = CompassKind.PILOT,
    val compassAt: Long = 0L,
    /** Position, route et vitesse fond issues du GPS (phrases NMEA RMC / VTG / GGA, ou GPS du téléphone). */
    val gps: GpsData? = null,
    /** Vent apparent (phrases NMEA MWV/VWR, ou datagrammes SeaTalk 10/11 en secours). */
    val windApparent: WindData? = null,
    /** Vent réel : reçu directement (NMEA MWV/VWT) si la passerelle le fournit, sinon calculé. */
    val windTrue: WindData? = null,
    /** Température de l'eau en °C (phrase NMEA MTW). */
    val waterTemp: Double? = null,
    val waterTempAt: Long = 0L,
    /** Mode démo actif : toutes les valeurs sont simulées (voir [DemoSimulator]), rien ne vient du bateau. */
    val demo: Boolean = false,
    /** Dernière commande reçue de la montre Garmin, avec son heure (vide = aucune). */
    val watchCmd: String = "",
    /** Envoi RMB vers le pilote (mode navigation + Track) : libellé du dernier envoi, et son heure. */
    val navTx: String = "",
    val navTxAt: Long = 0L,
    /** Cibles AIS reçues de la passerelle (clé = MMSI), affichées sur la carte. */
    val aisTargets: Map<Int, AisTarget> = emptyMap(),
    /** Autres utilisateurs vus via le relais de partage (clé = nom), affichés sur la carte. */
    val sharePeers: Map<String, PositionShare.Peer> = emptyMap(),
    /** État de la connexion au relais de partage : "" = coupé, sinon libellé (connecté / erreur…). */
    val shareStatus: String = "",
)

/**
 * Cerveau unique du NMEA dans l'appli : possède l'unique liaison avec la passerelle du bateau
 * (TCP ou UDP), décode les trames (GPS, cap, vent, température de l'eau, SeaTalk du pilote), envoie
 * les commandes au pilote ST2000, et alimente à la fois la carte (position du bateau), le panneau
 * pilote, le panneau des données NMEA et la montre Garmin.
 *
 * La liaison n'est ouverte que si quelque chose en a besoin (voir [configure]) : source de position
 * = passerelle, panneau pilote ou NMEA ouvert, ou montre Garmin activée.
 */
class PilotViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = AppPrefs(app)

    private val _ui = MutableStateFlow(loadState())
    val ui: StateFlow<UiState> = _ui

    /** Synchronisation avec une montre Garmin (PiloteWatch), désactivée par défaut. Voir GarminBridge.kt. */
    private val garminBridge = GarminBridge(
        app = app,
        onCommand = { cmd -> onWatchCommand(cmd) },
        onTack = { toPort -> onWatchTack(toPort) },
        onUnknown = { text -> onWatchRaw(text) },
    )
    val garminStatus: StateFlow<GarminStatus> = garminBridge.status

    /** Vrai quand la source de position choisie dans les réglages est la passerelle NMEA. */
    @Volatile
    private var gatewaySource = prefs.source == AppPrefs.Source.GATEWAY

    private val phoneGps = PhoneGps(app) { gps ->
        if (!gatewaySource && !demoActive) _ui.update { it.copy(gps = gps) }
    }
    private var foreground = false

    /** La liaison passerelle doit-elle être ouverte / le GPS du téléphone doit-il alimenter les panneaux ? */
    private var wantGateway = false
    private var wantPhoneData = false

    // Fragments du vent apparent reçus séparément en SeaTalk brut (datagramme 10 = angle, 11 = vitesse),
    // à combiner. Non utilisés si la passerelle traduit déjà le vent en phrases NMEA (MWV/VWR).
    private var stalkWindAngle: Double? = null
    private var stalkWindSpeed: Double? = null

    // Journal de diagnostic : dernière trame reçue de chaque type, et dernières commandes envoyées.
    private val rxByType = LinkedHashMap<String, String>()
    private var lastRxEmit = 0L
    private val _rxTypes = MutableStateFlow<Map<String, String>>(emptyMap())
    val rxTypes: StateFlow<Map<String, String>> = _rxTypes
    private val _txLog = MutableStateFlow<List<String>>(emptyList())
    val txLog: StateFlow<List<String>> = _txLog

    // Cibles AIS courante (clé = MMSI) : alimentées par les phrases !AIVDM/!AIVDO de la passerelle,
    // ou simulées en mode démo. Les cibles sans position récente sont retirées périodiquement.
    private val aisTargets = HashMap<Int, AisTarget>()
    private var lastAisPrune = 0L

    // Partage de position via relais Internet (auto-hébergé) : envoi périodique de ma position,
    // réception des positions des autres. Indépendant de la passerelle du bateau.
    private val sharePeers = HashMap<String, PositionShare.Peer>()
    private var shareJob: Job? = null
    @Volatile private var shareSocket: Socket? = null
    @Volatile private var shareOut: java.io.OutputStreamWriter? = null

    private var job: Job? = null

    // Mode démo : données simulées pour tester l'affichage et la montre sans bateau. Volontairement
    // jamais mémorisé : au prochain lancement de l'appli, le mode démo est toujours désactivé.
    @Volatile
    var demoActive = false
        private set
    private var demoJob: Job? = null
    private var demoSim: DemoSimulator? = null
    private val demoLock = Any()

    @Volatile
    private var tcpSocket: Socket? = null

    @Volatile
    private var udpSocket: DatagramSocket? = null

    /** Fonction d'envoi de la liaison active (TCP ou UDP), null si aucune liaison. */
    @Volatile
    private var sender: ((ByteArray) -> Unit)? = null
    private val writeLock = Any()

    init {
        if (prefs.garminEnabled) {
            garminBridge.setEnabled(true)
        }
    }

    private fun loadState(): UiState = UiState(
        host = prefs.gatewayHost,
        port = prefs.gatewayPort,
        protocol = prefs.gatewayProtocol,
        listenPort = prefs.gatewayListenPort,
    )

    // ------------------------------------------------------------------------------------------
    // Ce que l'activité demande
    // ------------------------------------------------------------------------------------------

    /**
     * Indique ce dont l'appli a besoin en ce moment.
     * @param connectGateway ouvrir la liaison avec la passerelle du bateau
     * @param phoneData faire tourner le GPS du téléphone pour les panneaux pilote / NMEA
     *   (la carte utilise sa propre écoute du GPS quand la source est le téléphone)
     */
    fun configure(connectGateway: Boolean, phoneData: Boolean) {
        wantPhoneData = phoneData
        refreshPhoneGps()
        if (connectGateway == wantGateway && (!connectGateway || job?.isActive == true)) return
        wantGateway = connectGateway
        connect()
    }

    /** Relit les réglages (connexion, source de position) après un passage par l'écran Réglages. */
    fun reloadSettings() {
        refreshShare()
        val old = _ui.value
        val fresh = loadState()
        val connectionChanged = old.host != fresh.host || old.port != fresh.port ||
            old.protocol != fresh.protocol || old.listenPort != fresh.listenPort
        val newGatewaySource = prefs.source == AppPrefs.Source.GATEWAY
        val sourceChanged = newGatewaySource != gatewaySource
        gatewaySource = newGatewaySource

        if (connectionChanged) {
            _ui.update {
                it.copy(
                    host = fresh.host,
                    port = fresh.port,
                    protocol = fresh.protocol,
                    listenPort = fresh.listenPort,
                    frame = null,
                    lastFrameAt = 0L,
                    lastRx = "",
                    error = null,
                    compass = null,
                    gps = null,
                    windApparent = null,
                    windTrue = null,
                    waterTemp = null,
                    waterTempAt = 0L,
                )
            }
            stalkWindAngle = null
            stalkWindSpeed = null
            synchronized(rxByType) { rxByType.clear() }
            _rxTypes.value = emptyMap()
            if (wantGateway) connect()
        } else if (sourceChanged) {
            _ui.update { it.copy(gps = null) }
        }
        refreshPhoneGps()
    }

    /** Appelé quand l'appli passe au premier plan ou en arrière-plan : le GPS du téléphone ne tourne qu'au premier plan. */
    fun setForeground(isForeground: Boolean) {
        foreground = isForeground
        refreshPhoneGps()
    }

    /** Démarre ou arrête le GPS du téléphone selon la source choisie, l'autorisation et l'état de l'appli. */
    fun refreshPhoneGps() {
        if (foreground && wantPhoneData && !gatewaySource && !demoActive) phoneGps.start() else phoneGps.stop()
    }

    fun setGarminEnabled(enabled: Boolean) {
        prefs.garminEnabled = enabled
        garminBridge.setEnabled(enabled)
    }

    // ------------------------------------------------------------------------------------------
    // Mode démo
    // ------------------------------------------------------------------------------------------

    /**
     * Active ou coupe le mode démo. Activé : la vraie liaison avec la passerelle est coupée, un bateau
     * simulé démarre à la position ([originLat], [originLon]) et alimente les panneaux, la carte et la
     * montre Garmin ; les commandes du pilote (panneau ou montre) agissent sur le pilote simulé.
     * Désactivé : retour à la vraie liaison.
     */
    fun setDemo(enabled: Boolean, originLat: Double, originLon: Double) {
        if (enabled == demoActive) return
        demoActive = enabled
        if (enabled) {
            job?.cancel()
            stopTransport()
            phoneGps.stop()
            synchronized(demoLock) { demoSim = DemoSimulator(originLat, originLon) }
            synchronized(rxByType) {
                rxByType.clear()
                rxByType["DÉMO"] = "Mode démo : données simulées, aucune trame reçue du bateau"
                _rxTypes.value = rxByType.toSortedMap()
            }
            _ui.update {
                it.copy(
                    demo = true,
                    link = Link.CONNECTED,
                    error = null,
                    lastTx = "",
                    lastRx = "Démo",
                    watchCmd = "",
                )
            }
            publishDemo(System.currentTimeMillis())
            demoJob = viewModelScope.launch(Dispatchers.Default) {
                while (isActive) {
                    delay(DEMO_STEP_MS)
                    synchronized(demoLock) { demoSim?.step(DEMO_STEP_MS / 1000.0) }
                    publishDemo(System.currentTimeMillis())
                }
            }
        } else {
            demoJob?.cancel()
            demoJob = null
            synchronized(demoLock) { demoSim = null }
            synchronized(rxByType) {
                rxByType.clear()
                _rxTypes.value = emptyMap()
            }
            stalkWindAngle = null
            stalkWindSpeed = null
            synchronized(aisTargets) { aisTargets.clear() }
            _ui.value = loadState()
            if (wantGateway) connect()
            refreshPhoneGps()
        }
    }

    /** Recopie l'état simulé dans l'état de l'appli (comme si les trames venaient d'arriver) et le pousse vers la montre. */
    private fun publishDemo(now: Long) {
        val snap = synchronized(demoLock) { demoSim?.snapshot() } ?: return
        _ui.update { st ->
            st.copy(
                demo = true,
                link = Link.CONNECTED,
                error = null,
                frame = PilotFrame(snap.heading, snap.target, snap.mode, snap.rudder),
                lastFrameAt = now,
                compass = snap.heading,
                compassKind = CompassKind.PILOT,
                compassAt = now,
                gps = GpsData(snap.cog, snap.sog, now, true, snap.lat, snap.lon),
                windApparent = WindData(snap.apparentAngle, snap.apparentSpeed, now),
                windTrue = WindData(snap.trueAngle, snap.trueSpeed, now),
                waterTemp = snap.waterTemp,
                waterTempAt = now,
                aisTargets = demoAisTargets(snap, now),
            )
        }
        garminBridge.pushStatus(_ui.value, now)
    }

    /**
     * Deux cibles AIS fictives pour le mode démo : un cargo qui avance vers le nord-est et un
     * voilier à l'ancre, pour voir les triangles et leurs fiches d'infos sans réseau AIS.
     */
    private fun demoAisTargets(snap: DemoSnapshot, now: Long): Map<Int, AisTarget> {
        val dLat = 0.02
        val dLon = 0.03
        val cargo = AisTarget(
            mmsi = 244710402,
            lat = snap.lat + dLat,
            lon = snap.lon + dLon,
            cog = 45.0,
            heading = 42.0,
            sog = 12.4,
            status = 0,
            name = "DEMO CARGO",
            callsign = "DEMO1",
            shipType = 70,
            destination = "BASTIA",
            lengthM = 180,
            beamM = 28,
            draughtM = 7.2,
            positionAt = now,
        )
        val sailboat = AisTarget(
            mmsi = 250051062,
            lat = snap.lat - dLat,
            lon = snap.lon - dLon * 0.5,
            cog = null,
            heading = null,
            sog = 0.0,
            status = 5,
            name = "DEMO VOILIER",
            callsign = "DEMO2",
            shipType = 36,
            lengthM = 12,
            beamM = 4,
            positionAt = now,
        )
        return mapOf(cargo.mmsi to cargo, sailboat.mmsi to sailboat)
    }

    /** Commande du pilote en démo : appliquée au pilote simulé, tracée dans le journal, affichage mis à jour aussitôt. */
    private fun demoCommand(cmd: PilotCommand) {
        val feedback = synchronized(demoLock) { demoSim?.command(cmd) } ?: return
        val stamp = LocalTime.now().format(TIME_FORMAT)
        val line = "${cmd.label}  (démo) $feedback"
        _ui.update { it.copy(lastTx = line, error = null) }
        _txLog.update { listOf("$stamp  $line") + it.take(14) }
        publishDemo(System.currentTimeMillis())
    }

    // ------------------------------------------------------------------------------------------
    // Partage de position via relais Internet (auto-hébergé)
    // ------------------------------------------------------------------------------------------

    /** (Re)démarre ou coupe la connexion au relais selon les réglages. */
    fun refreshShare() {
        if (prefs.shareEnabled && prefs.shareHost.isNotEmpty() && prefs.shareName.isNotEmpty()) {
            startShare()
        } else {
            stopShare()
        }
    }

    private fun startShare() {
        stopShare()
        shareJob = viewModelScope.launch(Dispatchers.IO) {
            val host = prefs.shareHost
            val port = prefs.sharePort
            val name = prefs.shareName
            try {
                val socket = Socket()
                socket.connect(InetSocketAddress(host, port), 8000)
                socket.soTimeout = 15_000
                val out = java.io.OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
                synchronized(sharePeers) { sharePeers.clear() }
                shareSocket = socket
                shareOut = out
                _ui.update { it.copy(shareStatus = "connecté à $host:$port") }
                out.write(PositionShare.encodeHello(name)); out.write('
'); out.flush()
                // Boucle de lecture : positions reçues du relais.
                val reader = java.io.BufferedReader(java.io.InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                var line: String?
                while (isActive && run { line = reader.readLine(); line != null }) {
                    val l = line!!
                    val (peer, _) = PositionShare.decode(l)
                    if (peer != null && peer.id != name) {
                        synchronized(sharePeers) {
                            sharePeers[peer.id] = peer
                            PositionShare.prune(sharePeers, System.currentTimeMillis())
                            _ui.update { st -> st.copy(sharePeers = sharePeers.toMap()) }
                        }
                    }
                }
            } catch (e: Exception) {
                if (isActive) _ui.update { it.copy(shareStatus = "erreur : ${e.message?.take(80) ?: e.javaClass.simpleName}") }
            } finally {
                shareSocket = null
                shareOut = null
                synchronized(sharePeers) { sharePeers.clear() }
                if (isActive) _ui.update { it.copy(sharePeers = emptyMap(), shareStatus = "") }
            }
        }
        // Envoi périodique de ma position (toutes les 5 s), tant que la connexion vit.
        viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(5000)
                val out = shareOut ?: continue
                val g = _ui.value.gps
                val lat = g?.lat
                val lon = g?.lon
                if (lat != null && lon != null && g.fix) {
                    try {
                        val msg = PositionShare.encodePosition(
                            prefs.shareName, lat, lon,
                            g.cog?.toDouble(), g.sog, _ui.value.compass?.toDouble(),
                            System.currentTimeMillis(),
                        )
                        out.write(msg); out.write('
'); out.flush()
                    } catch (_: Exception) { break }
                }
            }
        }
    }

    private fun stopShare() {
        shareJob?.cancel()
        shareJob = null
        try {
            shareOut?.write(PositionShare.encodeBye(prefs.shareName)); shareOut?.write('
'); shareOut?.flush()
        } catch (_: Exception) {}
        try { shareSocket?.close() } catch (_: Exception) {}
        shareSocket = null
        shareOut = null
        synchronized(sharePeers) { sharePeers.clear() }
        _ui.update { it.copy(sharePeers = emptyMap(), shareStatus = "") }
    }

    // ------------------------------------------------------------------------------------------
    // Envoi
    // ------------------------------------------------------------------------------------------

    fun send(cmd: PilotCommand) {
        tackJob?.cancel()
        sendInternal(cmd)
    }

    /** Envoi effectif (démo ou réel), sans toucher à un virement en cours — voir tack(). */
    private fun sendInternal(cmd: PilotCommand) {
        if (demoActive) {
            demoCommand(cmd)
        } else {
            transmit(cmd.label, SeaTalkCodec.toStalk(cmd.datagram))
        }
    }

    private var tackJob: Job? = null

    /**
     * Virement de bord (depuis la montre, voir GarminBridge.kt) : il n'existe pas de commande
     * SeaTalk native confirmée pour un virement direct de 90° en un seul datagramme. Neuf envois
     * de ±10° à la suite, espacés d'une courte pause, reproduisent le même virement avec des
     * commandes déjà éprouvées (et compatibles avec le mode démo, puisqu'ils passent par
     * sendInternal comme un bouton normal). N'importe quelle autre commande (bouton du panneau,
     * ou un autre appui sur la montre) annule la suite en cours via send(), pour que Standby par
     * exemple arrête bien le virement tout de suite.
     */
    fun tack(toPort: Boolean) {
        tackJob?.cancel()
        tackJob = viewModelScope.launch {
            val step = if (toPort) PilotCommand.MINUS_10 else PilotCommand.PLUS_10
            repeat(9) {
                sendInternal(step)
                delay(150)
            }
        }
    }

    /** Message de la montre qui n'a pas pu être interprété (diagnostic) : tracé dans le journal. */
    private fun onWatchRaw(text: String) {
        val stamp = LocalTime.now().format(TIME_FORMAT)
        _txLog.update { listOf("$stamp  Montre -> $text") + it.take(14) }
    }

    /** Commande reçue de la montre Garmin : mémorisée (affichée dans le panneau et le journal), puis exécutée. */
    private fun onWatchCommand(cmd: PilotCommand) {
        val stamp = LocalTime.now().format(TIME_FORMAT)
        _ui.update { it.copy(watchCmd = "${cmd.label} à $stamp") }
        _txLog.update { listOf("$stamp  Montre -> ${cmd.label}") + it.take(14) }
        send(cmd)
    }

    /** Virement de bord reçu de la montre Garmin : mémorisé (affiché dans le panneau et le journal), puis exécuté. */
    private fun onWatchTack(toPort: Boolean) {
        val stamp = LocalTime.now().format(TIME_FORMAT)
        val label = if (toPort) "Virement 90° Bâbord" else "Virement 90° Tribord"
        _ui.update { it.copy(watchCmd = "$label à $stamp") }
        _txLog.update { listOf("$stamp  Montre -> $label") + it.take(14) }
        tack(toPort)
    }

    /**
     * Envoi d'une trame saisie à la main (diagnostic). Si la phrase commence par '$' et n'a pas de
     * checksum, il est ajouté.
     */
    fun sendRaw(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        if (demoActive) {
            _ui.update { it.copy(lastTx = "Libre  (démo : trame non envoyée)") }
            return
        }
        val sentence =
            if (t.startsWith("$") && !t.contains('*')) {
                t + "*" + "%02X".format(SeaTalkCodec.checksum(t.substring(1)))
            } else {
                t
            }
        transmit("Libre", sentence)
    }

    /**
     * Phrase RMB du waypoint courant (mode navigation + Track du pilote) : envoyée vers la passerelle
     * toutes les ~2 s par MainActivity, silencieusement — elle ne pollue ni le « dernier envoi » ni
     * le journal des commandes du panneau. [label] sert uniquement à l'indicateur du panneau pilote.
     */
    fun sendNavRmb(label: String, sentence: String) {
        if (demoActive) {
            _ui.update {
                it.copy(
                    navTx = if (label.isEmpty()) "" else "$label (démo)",
                    navTxAt = System.currentTimeMillis(),
                )
            }
            return
        }
        val payload = (sentence + "\r\n").toByteArray(Charsets.US_ASCII)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val tx = sender
                if (tx == null) {
                    _ui.update { it.copy(error = "Non connecté : RMB non envoyé") }
                    return@launch
                }
                synchronized(writeLock) { tx(payload) }
                _ui.update {
                    it.copy(navTx = label, navTxAt = System.currentTimeMillis(), error = null)
                }
            } catch (e: Exception) {
                _ui.update { it.copy(error = "Envoi RMB impossible : " + (e.message ?: e.javaClass.simpleName)) }
            }
        }
    }

    private fun transmit(label: String, sentence: String) {
        val payload = (sentence + "\r\n").toByteArray(Charsets.US_ASCII)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val tx = sender
                if (tx == null) {
                    _ui.update { it.copy(error = "Non connecté : commande non envoyée") }
                    return@launch
                }
                synchronized(writeLock) { tx(payload) }
                _ui.update { it.copy(lastTx = label + "  " + sentence, error = null) }
                val stamp = LocalTime.now().format(TIME_FORMAT)
                _txLog.update { listOf("$stamp  $label  $sentence") + it.take(14) }
            } catch (e: Exception) {
                _ui.update { it.copy(error = "Envoi impossible : " + (e.message ?: e.javaClass.simpleName)) }
            }
        }
    }

    // ------------------------------------------------------------------------------------------
    // Liaison avec la passerelle
    // ------------------------------------------------------------------------------------------

    private fun connect() {
        job?.cancel()
        stopTransport()
        if (demoActive) return
        if (!wantGateway) {
            _ui.update { it.copy(link = Link.DISCONNECTED, error = null) }
            return
        }
        job = viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                val st = _ui.value
                try {
                    _ui.update { it.copy(link = Link.CONNECTING) }
                    when (st.protocol) {
                        AppPrefs.Protocol.TCP -> runTcp(st.host, st.port)
                        AppPrefs.Protocol.UDP -> runUdp(st.host, st.port, st.listenPort)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (isActive) {
                        _ui.update { it.copy(error = e.message ?: e.javaClass.simpleName) }
                    }
                }
                if (!isActive) break
                _ui.update { it.copy(link = Link.DISCONNECTED) }
                delay(2_000)
            }
        }
    }

    /** Liaison TCP : se connecte à la passerelle et lit les lignes reçues jusqu'à coupure. */
    private fun CoroutineScope.runTcp(host: String, port: Int) {
        val sock = openTcpSocket(host, port)
        try {
            tcpSocket = sock
            val out = sock.getOutputStream()
            sender = { bytes ->
                out.write(bytes)
                out.flush()
            }
            _ui.update { it.copy(link = Link.CONNECTED, error = null) }
            val reader = sock.getInputStream().bufferedReader(Charsets.US_ASCII)
            while (isActive) {
                val line = reader.readLine() ?: break
                handleLine(line)
            }
        } finally {
            if (tcpSocket === sock) {
                tcpSocket = null
                sender = null
            }
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Liaison UDP : écoute sur [listenPort] (trames envoyées par la passerelle vers le téléphone,
     * en unicast ou en broadcast) et envoie les commandes depuis la même socket vers [host]:[port].
     * Si [host] est vide, les commandes sont envoyées à la dernière adresse ayant émis une trame.
     */
    private fun CoroutineScope.runUdp(host: String, port: Int, listenPort: Int) {
        // Force le trafic de l'appli sur le Wi-Fi, même si celui-ci n'a pas d'accès Internet.
        val cm = getApplication<Application>().getSystemService(ConnectivityManager::class.java)
        findWifi(cm)?.let { cm.bindProcessToNetwork(it) }

        val fixedDest: InetAddress? = if (host.isNotBlank()) InetAddress.getByName(host) else null
        var learnedDest: InetAddress? = null

        val ds = DatagramSocket(null as SocketAddress?)
        try {
            ds.reuseAddress = true
            ds.broadcast = true
            ds.bind(InetSocketAddress(listenPort))
            ds.soTimeout = 1_000
            udpSocket = ds
            sender = { bytes ->
                val dest = fixedDest ?: learnedDest
                    ?: throw IOException("Adresse de la passerelle inconnue : aucune trame reçue pour l'instant")
                ds.send(DatagramPacket(bytes, bytes.size, dest, port))
            }
            _ui.update { it.copy(link = Link.CONNECTED, error = null) }

            val buf = ByteArray(2048)
            val packet = DatagramPacket(buf, buf.size)
            while (isActive) {
                try {
                    packet.length = buf.size
                    ds.receive(packet)
                    learnedDest = packet.address
                    String(packet.data, 0, packet.length, Charsets.US_ASCII)
                        .lineSequence()
                        .filter { it.isNotBlank() }
                        .forEach { handleLine(it) }
                } catch (_: SocketTimeoutException) {
                    // Aucune trame pendant 1 s : on reboucle pour rester réactif à l'annulation.
                }
            }
        } finally {
            if (udpSocket === ds) {
                udpSocket = null
                sender = null
            }
            ds.close()
        }
    }

    /** Clé de regroupement du journal : `STALK 84`, `\$GPRMC`, etc. */
    private fun lineKey(line: String): String {
        val parts = line.trim().substringBefore('*').split(',')
        val head = parts[0].ifBlank { "?" }
        return if (head == "\$STALK" && parts.size > 1) "STALK " + parts[1].uppercase() else head.take(12)
    }

    private fun handleLine(line: String) {
        val now = System.currentTimeMillis()
        synchronized(rxByType) {
            rxByType[lineKey(line)] = line.trim().take(120)
            if (now - lastRxEmit > 500) {
                lastRxEmit = now
                _rxTypes.value = rxByType.toSortedMap()
            }
        }
        val stalk = SeaTalkCodec.parseStalk(line)
        val frame = stalk?.let { SeaTalkCodec.decodePilotFrame(it) }
        val pilotHeading = frame?.heading ?: stalk?.let { SeaTalkCodec.decodeHeading9C(it) }
        val nmea = if (stalk == null) Nmea.parse(line) else null
        // Phrases AIS (!AIVDM/!AIVDO) : cibles affichées sur la carte, indépendamment du reste.
        val ais = AisDecoder.parse(line, now)
        if (ais != null) {
            synchronized(aisTargets) {
                val old = aisTargets[ais.mmsi]
                aisTargets[ais.mmsi] = when (ais) {
                    is AisUpdate.Position -> (old ?: AisTarget(ais.mmsi)).copy(
                        lat = ais.lat,
                        lon = ais.lon,
                        cog = ais.cog,
                        heading = ais.heading,
                        sog = ais.sog,
                        status = ais.status,
                        positionAt = ais.at,
                    )
                    is AisUpdate.Static -> (old ?: AisTarget(ais.mmsi)).copy(
                        name = ais.name ?: old?.name,
                        callsign = ais.callsign ?: old?.callsign,
                        shipType = ais.shipType ?: old?.shipType,
                        destination = ais.destination ?: old?.destination,
                        lengthM = ais.lengthM ?: old?.lengthM,
                        beamM = ais.beamM ?: old?.beamM,
                        draughtM = ais.draughtM ?: old?.draughtM,
                    )
                }
                if (now - lastAisPrune > AisDecoder.TARGET_STALE_MS / 2) {
                    lastAisPrune = now
                    AisDecoder.prune(aisTargets, now)
                }
            }
            _ui.update { st -> st.copy(aisTargets = synchronized(aisTargets) { aisTargets.toMap() }) }
        }

        // Vent apparent en SeaTalk brut (datagrammes 10/11), reçus en deux trames séparées à combiner.
        // Ignoré dès que des phrases NMEA de vent arrivent (celles-ci sont prioritaires, voir plus bas).
        stalk?.let { SeaTalkCodec.decodeApparentWindAngle(it) }?.let { stalkWindAngle = it }
        stalk?.let { SeaTalkCodec.decodeApparentWindSpeed(it) }?.let { stalkWindSpeed = it }
        val stalkWind: WindUpdate? = if (stalk != null && (stalk.getOrNull(0) == 0x10 || stalk.getOrNull(0) == 0x11)) {
            val a = stalkWindAngle
            val s = stalkWindSpeed
            if (a != null && s != null) WindUpdate(a, s, apparent = true) else null
        } else {
            null
        }

        _ui.update { st ->
            var n = st.copy(lastRx = line.take(90))
            if (frame != null) n = n.copy(frame = frame, lastFrameAt = now)
            if (pilotHeading != null) {
                n = n.copy(compass = pilotHeading, compassKind = CompassKind.PILOT, compassAt = now)
            }
            when (nmea) {
                is GpsUpdate -> {
                    // Ignoré quand la source choisie est le GPS du téléphone.
                    if (gatewaySource) {
                        val old = n.gps
                        n = n.copy(
                            gps = GpsData(
                                cog = nmea.cog?.roundToInt()?.mod(360),
                                sog = nmea.sog,
                                at = now,
                                fix = nmea.valid,
                                lat = nmea.lat ?: old?.lat,
                                lon = nmea.lon ?: old?.lon,
                            ),
                        )
                    }
                }
                is PositionUpdate -> {
                    if (gatewaySource) {
                        val old = n.gps
                        n = n.copy(
                            gps = GpsData(
                                cog = old?.cog,
                                sog = old?.sog,
                                at = now,
                                fix = true,
                                lat = nmea.lat,
                                lon = nmea.lon,
                            ),
                        )
                    }
                }
                is HeadingUpdate -> {
                    // Le compas du pilote reste prioritaire tant qu'il partage son cap.
                    val pilotFresh = n.compassKind == CompassKind.PILOT && now - n.compassAt < 5_000
                    if (!pilotFresh) {
                        n = n.copy(
                            compass = nmea.degrees.roundToInt().mod(360),
                            compassKind = if (nmea.magnetic) CompassKind.NMEA_MAG else CompassKind.NMEA_TRUE,
                            compassAt = now,
                        )
                    }
                }
                is WindUpdate -> {
                    val w = WindData(nmea.angleDeg.roundToInt().mod(360), nmea.speedKnots, now)
                    n = if (nmea.apparent) n.copy(windApparent = w) else n.copy(windTrue = w)
                }
                is WaterTempUpdate -> n = n.copy(waterTemp = nmea.celsius, waterTempAt = now)
                null -> Unit
            }
            // Vent apparent en SeaTalk brut : seulement si aucune phrase NMEA de vent n'est arrivée pour cette ligne.
            if (nmea !is WindUpdate && stalkWind != null) {
                n = n.copy(windApparent = WindData(stalkWind.angleDeg.roundToInt().mod(360), stalkWind.speedKnots, now))
            }
            // Vent réel calculé si aucune valeur directe (MWV/VWT) récente n'est disponible.
            val currentTrue = n.windTrue
            val trueFresh = currentTrue != null && !currentTrue.computed && now - currentTrue.at < 8_000
            if (!trueFresh) {
                val wa = n.windApparent
                val waAngle = wa?.angleDeg
                val waSpeed = wa?.speedKnots
                val boatSpeed = n.gps?.takeIf { now - it.at < 10_000 }?.sog
                n = if (wa != null && waAngle != null && waSpeed != null && now - wa.at < 8_000 && boatSpeed != null) {
                    val (angle, speed) = WindMath.trueWind(waAngle.toDouble(), waSpeed, boatSpeed)
                    n.copy(windTrue = WindData(angle.roundToInt().mod(360), speed, now, computed = true))
                } else if (currentTrue?.computed == true) {
                    n.copy(windTrue = null)
                } else {
                    n
                }
            }
            n
        }
        garminBridge.pushStatus(_ui.value, now)
    }

    private fun findWifi(cm: ConnectivityManager): Network? =
        cm.allNetworks.firstOrNull { network ->
            cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }

    /**
     * Ouvre la socket TCP en la forçant sur le Wi-Fi : sans cela, Android peut router le trafic
     * vers la 4G/5G quand le Wi-Fi de la passerelle n'a pas d'accès Internet.
     */
    private fun openTcpSocket(host: String, port: Int): Socket {
        val cm = getApplication<Application>().getSystemService(ConnectivityManager::class.java)
        val wifi = findWifi(cm)
        val s: Socket = wifi?.socketFactory?.createSocket() ?: Socket()
        s.tcpNoDelay = true
        s.soTimeout = 30_000
        s.connect(InetSocketAddress(host, port), 3_000)
        return s
    }

    private fun stopTransport() {
        sender = null
        try {
            tcpSocket?.close()
        } catch (_: Exception) {
        }
        try {
            udpSocket?.close()
        } catch (_: Exception) {
        }
        tcpSocket = null
        udpSocket = null
    }

    override fun onCleared() {
        phoneGps.stop()
        job?.cancel()
        demoJob?.cancel()
        stopTransport()
        garminBridge.setEnabled(false)
    }

    companion object {
        private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
        private const val DEMO_STEP_MS = 500L
    }
}
