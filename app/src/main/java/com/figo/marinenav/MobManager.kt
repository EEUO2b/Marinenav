package com.figo.marinenav

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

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
) {
    private val handler = Handler(Looper.getMainLooper())

    private val _mob = MutableStateFlow<MobEvent?>(null)
    val mob: StateFlow<MobEvent?> = _mob

    /** Vrai quand le périphérique Bluetooth surveillé est actuellement connecté. */
    private val _btConnected = MutableStateFlow(false)
    val btConnected: StateFlow<Boolean> = _btConnected

    private var countdownRunnable: Runnable? = null
    private var pendingSinceMs: Long = 0L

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

    /** Déclenche un MOB manuellement (bouton écran ou montre) à la dernière position connue. */
    fun triggerManual(reason: String) {
        val pos = currentPosition() ?: return
        trigger(pos.first, pos.second, reason)
    }

    /** Déclenche un MOB (manuel ou auto) à la position donnée. */
    fun trigger(lat: Double, lon: Double, reason: String) {
        val event = MobEvent(lat, lon, System.currentTimeMillis(), reason)
        _mob.value = event
        onMobTriggered(event)
    }

    /** Annule le MOB en cours (retour à la normale). */
    fun clear() {
        _mob.value = null
        cancelCountdown()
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
