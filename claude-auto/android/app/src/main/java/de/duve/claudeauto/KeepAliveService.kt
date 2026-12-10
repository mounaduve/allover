package de.duve.claudeauto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * Hält die App wach, solange auf eine Antwort gewartet oder vorgelesen wird – ersetzt die frühere Musik-App.
 * Keine Mediensitzung mehr: die Lenkradtasten und die Musik bleiben bei der Musik-App, die gerade läuft.
 */
class KeepAliveService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val check = object : Runnable {
        override fun run() {
            if (Hub.anyWaiting() || Hub.speaker.speaking || Hub.recording) main.postDelayed(this, 5_000)
            else { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Hub.init(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Claude Auto", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, TalkActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Claude wartet auf Antwort")
            .setSmallIcon(R.drawable.ic_mic)
            .setContentIntent(open)
            .build()
        // Mit Mikrofon, damit das Gespräch am Handy auch im Hintergrund weiter zuhören kann; das erlaubt Android
        // nur, wenn die App gerade sichtbar ist – sonst (z. B. aus dem Auto) nur fürs Vorlesen
        try {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) {
            try { startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) }
            catch (e2: Exception) { Hub.log("Wachhalten verweigert: $e2"); stopSelf(); return START_NOT_STICKY }
        }
        main.removeCallbacks(check)
        main.postDelayed(check, 5_000)
        return START_NOT_STICKY
    }

    override fun onDestroy() { main.removeCallbacks(check); super.onDestroy() }

    companion object {
        const val CHANNEL = "auto"
        fun start(c: android.content.Context) {
            try { c.startForegroundService(Intent(c, KeepAliveService::class.java)) }
            catch (e: Exception) { Hub.log("Wachhalten nicht möglich: $e") }
        }
    }
}
