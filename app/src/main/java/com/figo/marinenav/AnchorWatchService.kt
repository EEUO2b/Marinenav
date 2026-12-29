package com.figo.marinenav

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.telephony.SmsManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.concurrent.Executors
import javax.mail.Authenticator
import javax.mail.Message
import javax.mail.PasswordAuthentication
import javax.mail.Session
import javax.mail.Transport
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Service de surveillance de mouillage : le GPS du téléphone mesure en continu la distance au
 * point d'ancrage. Si le bateau sort du rayon choisi, l'alarme sonne (sonnerie d'alarme en boucle
 * au volume maximum + vibration), une notification prioritaire s'affiche et un SMS / un e-mail
 * est envoyé selon les réglages. Une période de grâce de 5 minutes laisse le temps de s'installer,
 * et un avertissement « GPS perdu » apparaît si aucune position n'est reçue pendant 3 minutes.
 */
class AnchorWatchService : Service() {

    companion object {
        const val EXTRA_LAT = "anchor_lat"
        const val EXTRA_LON = "anchor_lon"
        const val EXTRA_RADIUS = "anchor_radius"
        const val ACTION_STOP = "com.figo.marinenav.anchor.STOP"
        const val NOTIF_STATUS_ID = 421
        const val NOTIF_ALARM_ID = 422
        const val EXTRA_GRACE_MIN = "anchor_grace_min"
        private const val CHANNEL_STATUS = "anchor_status"
        private const val CHANNEL_ALARM = "anchor_alarm"

        private const val GPS_LOST_MS = 3 * 60 * 1000L
        private const val ALERT_MIN_INTERVAL_MS = 10 * 60 * 1000L
        private const val CHECK_INTERVAL_MS = 30 * 1000L

        private const val STATUS_GRACE = 1
        private const val STATUS_OK = 2
        private const val STATUS_ALARM = 3
        private const val STATUS_GPS_LOST = 4

        // État partagé avec MainActivity (marqueur + cercle du rayon sur la carte, dialogue).
        @Volatile var active = false
            private set
        @Volatile var anchorSet = false
            private set
        @Volatile var anchorLat = 0.0
            private set
        @Volatile var anchorLon = 0.0
            private set
        @Volatile var anchorRadius = 60f
            private set
        @Volatile var statusText: String? = null
            private set

        /** Distance en mètres entre deux points GPS (formule de l'haversine). */
        fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2) * sin(dLat / 2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
            return 2 * 6371000.0 * asin(sqrt(a))
        }

        /** Déplace le point d'ancrage (glissé du marqueur sur la carte). */
        fun relocateAnchor(lat: Double, lon: Double) {
            anchorLat = lat
            anchorLon = lon
            anchorSet = true
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var locationManager: LocationManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var player: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private var started = false
    private var startedAt = 0L
    private var graceMs = 5 * 60 * 1000L
    private var lastFixAt = 0L
    private var lastDistance: Double? = null
    private var status = STATUS_GRACE
    private var lastAlertAt = 0L

    private val locationListener = LocationListener { location -> onFix(location) }

    private val checkRunnable = object : Runnable {
        override fun run() {
            if (started) {
                evaluate()
                handler.postDelayed(this, CHECK_INTERVAL_MS)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            if (started) stopWatch() else stopSelf()
            return START_NOT_STICKY
        }
        if (!started) {
            val lat = intent?.getDoubleExtra(EXTRA_LAT, Double.NaN) ?: Double.NaN
            val lon = intent?.getDoubleExtra(EXTRA_LON, Double.NaN) ?: Double.NaN
            val radius = (intent?.getFloatExtra(EXTRA_RADIUS, 60f) ?: 60f).coerceIn(10f, 2000f)
            val graceMin = (intent?.getIntExtra(EXTRA_GRACE_MIN, 5) ?: 5).coerceIn(0, 240)
            startWatch(lat, lon, radius, graceMin)
        }
        return START_STICKY
    }

    private fun startWatch(lat: Double, lon: Double, radius: Float, graceMin: Int) {
        started = true
        active = true
        anchorRadius = radius
        graceMs = graceMin * 60 * 1000L
        if (!lat.isNaN() && !lon.isNaN()) {
            anchorLat = lat
            anchorLon = lon
            anchorSet = true
        }
        status = STATUS_GRACE
        statusText = getString(R.string.anchor_status_starting)
        startedAt = SystemClock.elapsedRealtime()
        createChannels()
        goForeground()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "marinenav:anchor").apply {
            setReferenceCounted(false)
            acquire(12 * 60 * 60 * 1000L) // garde-fou : la surveillance ne devrait jamais durer aussi longtemps
        }

        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (fine || coarse) {
            try {
                locationManager?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 4000L, 0f, locationListener)
            } catch (_: Exception) { }
        }
        handler.postDelayed(checkRunnable, CHECK_INTERVAL_MS)
    }

    /** Passe en avant-plan avec la notification de statut (obligatoire dès le démarrage du service). */
    private fun goForeground() {
        val notification = buildStatusNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_STATUS_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIF_STATUS_ID, notification)
        }
    }

    private fun createChannels() {
        notificationManager().createNotificationChannel(
            NotificationChannel(CHANNEL_STATUS, getString(R.string.anchor_channel_status), NotificationManager.IMPORTANCE_LOW)
        )
        notificationManager().createNotificationChannel(
            NotificationChannel(CHANNEL_ALARM, getString(R.string.anchor_channel_alarm), NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun onFix(location: Location) {
        lastFixAt = SystemClock.elapsedRealtime()
        if (!anchorSet) {
            // Aucune position connue au démarrage : le premier fix devient le point d'ancrage.
            anchorLat = location.latitude
            anchorLon = location.longitude
            anchorSet = true
        }
        lastDistance = distanceM(location.latitude, location.longitude, anchorLat, anchorLon)
        evaluate()
    }

    /** Réévalue l'état : grâce, OK, alarme ou GPS perdu. Hystérésis : l'alarme ne s'éteint que sous 80 % du rayon. */
    private fun evaluate() {
        if (!started) return
        val now = SystemClock.elapsedRealtime()
        val inGrace = now - startedAt < graceMs
        val fixAge = now - (if (lastFixAt == 0L) startedAt else lastFixAt)
        val gpsLost = fixAge > GPS_LOST_MS
        val dist = lastDistance
        val newStatus = when {
            inGrace -> STATUS_GRACE
            dist != null && dist > anchorRadius -> STATUS_ALARM
            gpsLost -> STATUS_GPS_LOST
            dist != null && dist < anchorRadius * 0.8f -> STATUS_OK
            status == STATUS_ALARM -> STATUS_ALARM
            else -> STATUS_OK
        }
        if (newStatus != status) {
            status = newStatus
            when (newStatus) {
                STATUS_ALARM -> startAlarm()
                STATUS_OK -> {
                    stopAlarm()
                    statusText = okText()
                }
                STATUS_GPS_LOST -> {
                    stopAlarm()
                    statusText = getString(R.string.anchor_status_gps_lost)
                }
                STATUS_GRACE -> statusText = graceText(now)
            }
        } else if (newStatus == STATUS_GRACE) {
            statusText = graceText(now) // décompte de la période de grâce
        }
        if (newStatus == STATUS_ALARM) maybeSendAlerts(dist)
        updateStatusNotification()
    }

    private fun graceText(now: Long): String =
        getString(R.string.anchor_status_grace_fmt, ((startedAt + graceMs - now) / 60000L).toInt() + 1)

    private fun okText(): String {
        val d = lastDistance
        return getString(R.string.anchor_status_ok_fmt, if (d != null) Math.round(d) else 0L, Math.round(anchorRadius.toDouble()))
    }

    private fun startAlarm() {
        statusText = alarmText()
        // Sonnerie + vibration seulement si l'option est activée dans Réglages > Mouillage
        // (la notification d'alerte, elle, est toujours affichée).
        if (AppPrefs(this).anchorAlarmSoundEnabled) {
            playAlarmSound()
            startVibration()
        }
        showAlertNotification()
    }

    private fun alarmText(): String {
        val d = lastDistance
        return getString(R.string.anchor_status_alarm_fmt, if (d != null) Math.round(d) else 0L)
    }

    private fun stopAlarm() {
        player?.let {
            try { it.stop() } catch (_: Exception) { }
            try { it.release() } catch (_: Exception) { }
        }
        player = null
        vibrator?.cancel()
        vibrator = null
        notificationManager().cancel(NOTIF_ALARM_ID)
    }

    /** Sonnerie d'alarme en boucle, au volume maximum du flux alarme. */
    private fun playAlarmSound() {
        if (player != null) return
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: return
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try {
            audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        } catch (_: Exception) { }
        try {
            player = MediaPlayer().apply {
                setDataSource(this@AnchorWatchService, uri)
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
            player = null
        }
    }

    private fun startVibration() {
        val v: Vibrator = if (Build.VERSION.SDK_INT >= 31) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        vibrator = v
        try {
            v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 1000, 1000), 0))
        } catch (_: Exception) { }
    }

    /** Notification prioritaire avec intention plein écran : s'affiche par-dessus tout, même écran verrouillé. */
    private fun showAlertNotification() {
        val fullScreen = PendingIntent.getActivity(
            this, 10, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 11, Intent(this, AnchorWatchService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ALARM)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.anchor_alert_title))
            .setContentText(statusText)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setOngoing(true)
            .setFullScreenIntent(fullScreen, true)
            .addAction(0, getString(R.string.anchor_notification_stop), stop)
            .build()
        notificationManager().notify(NOTIF_ALARM_ID, notification)
    }

    private fun buildStatusNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 12, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 13, Intent(this, AnchorWatchService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_STATUS)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.anchor_watch_title))
            .setContentText(statusText ?: getString(R.string.anchor_status_starting))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, getString(R.string.anchor_notification_stop), stop)
            .build()
    }

    private fun updateStatusNotification() {
        notificationManager().notify(NOTIF_STATUS_ID, buildStatusNotification())
    }

    private fun notificationManager(): NotificationManager =
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    /** Envoie le SMS et l'e-mail d'alerte, au maximum une fois toutes les 10 minutes. */
    private fun maybeSendAlerts(dist: Double?) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAlertAt < ALERT_MIN_INTERVAL_MS) return
        lastAlertAt = now
        val p = AppPrefs(this)
        val position = String.format(Locale.US, "%.5f, %.5f", anchorLat, anchorLon)
        val dM = if (dist != null) Math.round(dist).toInt() else 0
        if (p.anchorSmsEnabled && p.anchorSmsNumber.isNotBlank() &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
        ) {
            try {
                @Suppress("DEPRECATION")
                SmsManager.getDefault().sendTextMessage(
                    p.anchorSmsNumber, null,
                    getString(R.string.anchor_alert_sms, anchorRadius.toInt(), dM, position),
                    null, null
                )
            } catch (_: Exception) { }
        }
        if (p.anchorEmailEnabled && p.anchorEmailTo.isNotBlank() &&
            p.anchorSmtpHost.isNotBlank() && p.anchorSmtpUser.isNotBlank()
        ) {
            sendEmail(p, getString(R.string.anchor_alert_email_body, dM, anchorRadius.toInt(), position))
        }
    }

    /** Envoie l'e-mail d'alerte par SMTP/TLS sur un thread dédié (javax.mail). */
    private fun sendEmail(p: AppPrefs, body: String) {
        val to = p.anchorEmailTo
        val host = p.anchorSmtpHost
        val port = p.anchorSmtpPort
        val user = p.anchorSmtpUser
        val pass = p.anchorSmtpPass
        val subject = getString(R.string.anchor_alert_email_subject)
        executor.execute {
            try {
                val props = Properties()
                props["mail.smtp.host"] = host
                props["mail.smtp.port"] = port.toString()
                props["mail.smtp.auth"] = "true"
                props["mail.smtp.starttls.enable"] = "true"
                props["mail.smtp.connectiontimeout"] = "15000"
                props["mail.smtp.timeout"] = "15000"
                val session = Session.getInstance(props, object : Authenticator() {
                    override fun getPasswordAuthentication(): PasswordAuthentication =
                        PasswordAuthentication(user, pass)
                })
                val message = MimeMessage(session)
                message.setFrom(InternetAddress(user))
                message.setRecipients(Message.RecipientType.TO, InternetAddress.parse(to))
                message.subject = subject
                message.setText(body)
                message.sentDate = Date()
                Transport.send(message)
            } catch (_: Exception) { }
        }
    }

    private fun stopWatch() {
        started = false
        active = false
        anchorSet = false
        statusText = null
        handler.removeCallbacks(checkRunnable)
        try { locationManager?.removeUpdates(locationListener) } catch (_: Exception) { }
        stopAlarm()
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        notificationManager().cancel(NOTIF_STATUS_ID)
        @Suppress("DEPRECATION")
        stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        if (started) stopWatch()
        executor.shutdown()
        super.onDestroy()
    }
}
