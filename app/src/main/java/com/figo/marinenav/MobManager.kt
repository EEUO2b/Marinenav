package com.figo.marinenav

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/**
 * Position MOB (Man Over Board) active : lieu et heure du déclenchement.
 */
data class MobEvent(
    val latitude: Double,
    val longitude: Double,
    val atMs: Long,
    val reason: String,
)

/**
 * Système MOB (Man Over Board) : mémorise la position d'un MOB déclenché manuellement (bouton
 * d'urgence écran ou montre Garmin) ou automatiquement après la perte du signal d'un périphérique
 * Bluetooth choisi dans les réglages.
 *
 * Le MOB auto repose sur les broadcasts Bluetooth ACTION_ACL_DISCONNECTED / ACTION_ACL_CONNECTED :
 * tant que le périphérique choisi est connecté, rien ne se passe ; s'il se déconnecte, un délai
 * configurable (Réglages > MOB) démarre, et le MOB se déclenche à son terme avec la dernière
 * position connue fournie par [currentPosition]. Si le périphérique se reconnecte avant la fin du
 * délai, le compte à rebours est annulé (évite les faux MOB sur une simple reconnexion).
 */
class MobManager(
    private val context: Context,
    private val prefs: AppPrefs,
    /** Dernière position connue du bateau (GPS téléphone ou passerelle), utilisée au déclenchement. */
    private val currentPosition: () -> Pair<Double, Double>?,
    /** Appelé quand un MOB est déclenché (manuel ou auto) — typiquement pour l'afficher sur la carte. */
    private val onMobTriggered: (MobEvent) -> Unit,
    /** Résultat de l'envoi du SMS de détresse : (envoyé, raison si échec). */
    private val onSmsResult: (sent: Boolean, reason: String) -> Unit = { _, _ -> },
) {
    private val handler = Handler(Looper.getMainLooper())

    private val _mob = MutableStateFlow<MobEvent?>(null)
    val mob: StateFlow<MobEvent?> = _mob

    /** Vrai quand le périphérique Bluetooth surveillé est actuellement connecté. */
    private val _btConnected = MutableStateFlow(false)
    val btConnected: StateFlow<Boolean> = _btConnected

    private var countdownRunnable: Runnable? = null
    private var pendingSinceMs: Long = 0L

    // Alarme sonore MOB : sonnerie d'alarme en boucle tant que le MOB est actif.
    private var alarmPlayer: MediaPlayer? = null
    private var vibrator: Vibrator? = null

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
            if (device?.address != prefs.mobBtAddress) return
            when (intent.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    _btConnected.value = true
                    cancelCountdown()
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    _btConnected.value = false
                    if (prefs.mobAutoEnabled && prefs.mobBtAddress.isNotEmpty()) startCountdown()
                }
            }
        }
    }

    /** Enregistre le récepteur Bluetooth ; à appeler quand l'appli passe au premier plan. */
    fun start() {
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        ContextCompat.registerReceiver(
            context, btReceiver, filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        refreshBtConnected()
        // Au retour au premier plan, si le périphérique surveillé est toujours perdu, le délai
        // repart (la perte a pu survenir pendant que l'appli était en arrière-plan).
        if (prefs.mobAutoEnabled && prefs.mobBtAddress.isNotEmpty() && !_btConnected.value) {
            startCountdown()
        }
    }

    /** Désenregistre le récepteur Bluetooth ; à appeler quand l'appli passe en arrière-plan. */
    fun stop() {
        try {
            context.unregisterReceiver(btReceiver)
        } catch (e: IllegalArgumentException) {
            // Pas enregistré : rien à faire.
        }
        cancelCountdown()
    }

    /** Arrêt complet (ViewModel détruit) : coupe aussi l'alarme sonore. */
    fun shutdown() {
        stop()
        stopAlarmSound()
    }

    /** Déclenche un MOB manuellement (bouton écran ou montre) à la dernière position connue. */
    fun triggerManual(reason: String) {
        val pos = currentPosition() ?: return
        trigger(pos.first, pos.second, reason)
    }

    /** Déclenche un MOB (manuel ou auto) à la position donnée, avec alarme et/ou SMS de détresse. */
    fun trigger(lat: Double, lon: Double, reason: String) {
        val event = MobEvent(lat, lon, System.currentTimeMillis(), reason)
        _mob.value = event
        if (prefs.mobAlarmSoundEnabled) playAlarmSound()
        sendDistressSms(lat, lon)
        onMobTriggered(event)
    }
    /** Annule le MOB en cours (retour à la normale) : arrête l'alarme. */
    fun clear() {
        _mob.value = null
        stopAlarmSound()
        cancelCountdown()
    }

    /** Sonnerie d'alarme en boucle, au volume maximum du flux alarme, jusqu'à [clear]. */
    private fun playAlarmSound() {
        if (alarmPlayer != null) return
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: return
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try {
            audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        } catch (_: Exception) { }
        try {
            alarmPlayer = MediaPlayer().apply {
                setDataSource(context, uri)
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                isLooping = true
                prepare()
                start()
            }
        } catch (_: Exception) {
            alarmPlayer = null
        }
        // Vibration en parallèle de la sonnerie.
        try {
            val v = if (Build.VERSION.SDK_INT >= 31) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator = v
            if (Build.VERSION.SDK_INT >= 26) {
                v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 500, 200, 500), 0))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(longArrayOf(0, 500, 200, 500), 0)
            }
        } catch (_: Exception) { }
    }

    private fun stopAlarmSound() {
        try {
            alarmPlayer?.stop()
            alarmPlayer?.release()
        } catch (_: Exception) { }
        alarmPlayer = null
        try {
            vibrator?.cancel()
        } catch (_: Exception) { }
        vibrator = null
    }

    /**
     * SMS de détresse « MOB » avec la position GPS, envoyé si l'option est cochée dans
     * Réglages > MOB. Le résultat (envoyé / motif d'échec) est remonté via [onSmsResult] :
     * la permission SEND_SMS doit avoir été accordée au préalable (demandée dans les
     * réglages ou au déclenchement manuel) — un MOB auto sans permission n'envoie rien.
     */
    private fun sendDistressSms(lat: Double, lon: Double) {
        if (!prefs.mobSmsEnabled) return
        val number = prefs.mobSmsNumber.trim()
        if (number.isEmpty()) {
            onSmsResult(false, "SMS MOB : aucun numéro destinataire renseigné")
            return
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            onSmsResult(false, "SMS MOB non envoyé : permission SEND_SMS non accordée")
            return
        }
        val position = String.format(Locale.US, "%.5f, %.5f", lat, lon)
        val message = context.getString(R.string.mob_distress_sms, position)
        try {
            @Suppress("DEPRECATION")
            SmsManager.getDefault().sendTextMessage(number, null, message, null, null)
            onSmsResult(true, "SMS MOB envoyé à $number")
        } catch (e: Exception) {
            onSmsResult(false, "SMS MOB non envoyé : ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun startCountdown() {
        cancelCountdown()
        pendingSinceMs = System.currentTimeMillis()
        val delaySec = prefs.mobAutoDelaySec
        countdownRunnable = Runnable {
            val pos = currentPosition()
            if (pos != null) {
                trigger(pos.first, pos.second, "MOB auto (perte Bluetooth)")
            }
            countdownRunnable = null
        }
        handler.postDelayed(countdownRunnable!!, delaySec * 1000L)
    }

    private fun cancelCountdown() {
        countdownRunnable?.let { handler.removeCallbacks(it) }
        countdownRunnable = null
    }

    /** Vrai si le périphérique surveillé est joignable right now (utile pour l'affichage des réglages). */
    fun isWatchedDeviceConnected(): Boolean {
        if (prefs.mobBtAddress.isEmpty()) return false
        if (!hasBluetoothPermission()) return false
        return try {
            BluetoothAdapter.getDefaultAdapter()
                ?.getRemoteDevice(prefs.mobBtAddress)
                ?.let { device -> isDeviceConnected(device) }
                ?: false
        } catch (e: Exception) {
            false
        }
    }

    private fun refreshBtConnected() {
        _btConnected.value = isWatchedDeviceConnected()
    }

    private fun isDeviceConnected(device: BluetoothDevice): Boolean {
        if (!hasBluetoothPermission()) return false
        return try {
            val m = BluetoothDevice::class.java.getMethod("isConnected")
            m.invoke(device) as? Boolean ?: false
        } catch (e: Exception) {
            false
        }
    }

    private fun hasBluetoothPermission(): Boolean {
        val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.BLUETOOTH)
        }
        return permissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    companion object {
        /** Liste les périphériques Bluetooth appairés (nom + adresse), pour le choix dans les réglages. */
        @Suppress("DEPRECATION")
        fun bondedDevices(context: Context): List<Pair<String, String>> {
            val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                arrayOf(Manifest.permission.BLUETOOTH)
            }
            if (permissions.any {
                    ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
                }) return emptyList()
            return try {
                BluetoothAdapter.getDefaultAdapter()?.bondedDevices
                    ?.map { (it.name ?: it.address) to it.address }
                    ?.sortedBy { it.first.lowercase() }
                    ?: emptyList()
            } catch (e: Exception) {
                emptyList()
            }
        }
    }
}
