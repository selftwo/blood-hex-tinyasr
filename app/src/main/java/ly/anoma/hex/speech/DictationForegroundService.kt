package ly.anoma.hex.speech

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import ly.anoma.hex.MainActivity
import ly.anoma.hex.R

/**
 * Foreground microphone service + PARTIAL_WAKE_LOCK for uninterrupted 30–60+ minute dictations
 * and full-context TinyASR transcription on Samsung One UI / Android 14–16.
 *
 * Uses `setUsesChronometer(true)` so the live elapsed duration ticks smoothly in the shade,
 * stops cleanly via `context.stopService()` (never throwing BackgroundServiceStartNotAllowedException),
 * and calls `stopSelf()` immediately if `startForeground()` cannot be entered.
 */
class DictationForegroundService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val lang = intent?.getStringExtra(EXTRA_LANG) ?: "TinyASR"
        val statusText = intent?.getStringExtra(EXTRA_STATUS) ?: "Recording durably offline"
        ensureChannel()
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_PAGE, MainActivity.PAGE_RECORDINGS)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.hex_mark)
            .setContentTitle("Blood Hex · $lang")
            .setContentText(statusText)
            .setUsesChronometer(true)
            .setWhen(System.currentTimeMillis())
            .setOngoing(true)
            .setContentIntent(openApp)
            .build()
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        }.getOrDefault(false)
        if (!started) {
            stopSelf()
            return START_NOT_STICKY
        }
        acquireWakeLock()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        releaseWakeLock()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BloodHex:LongDictation").apply {
                setReferenceCounted(false)
                // Safety cap of 2 hours so wake lock can never leak indefinitely
                acquire(2 * 60 * 60 * 1000L)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Long Dictation", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Keeps offline TinyASR microphone capture and transcription active during long dictations"
                    setSound(null, null)
                }
            )
        }
    }

    companion object {
        private const val CHANNEL_ID = "blood_hex_dictation"
        private const val NOTIFICATION_ID = 4077
        const val EXTRA_LANG = "lang"
        const val EXTRA_STATUS = "status"

        fun start(context: Context, lang: String, status: String = "Recording durably offline") {
            runCatching {
                val i = Intent(context.applicationContext, DictationForegroundService::class.java).apply {
                    putExtra(EXTRA_LANG, lang)
                    putExtra(EXTRA_STATUS, status)
                }
                context.applicationContext.startForegroundService(i)
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.applicationContext.stopService(
                    Intent(context.applicationContext, DictationForegroundService::class.java)
                )
            }
        }
    }
}
