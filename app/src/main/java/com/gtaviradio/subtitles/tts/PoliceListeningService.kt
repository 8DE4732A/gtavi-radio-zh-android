package com.gtaviradio.subtitles.tts

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import com.gtaviradio.subtitles.MainActivity
import com.gtaviradio.subtitles.R
import com.gtaviradio.subtitles.audio.RecognitionController
import com.gtaviradio.subtitles.data.SettingsRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

/** All ownership transitions occur on Android's main thread. */
internal object PhoneRecognitionSession {
    private var controller: RecognitionController? = null
    private var activities = 0
    private var service = false

    fun attachActivity(context: Context): RecognitionController {
        activities++
        return controller ?: RecognitionController(context.applicationContext).also { controller = it }
    }

    fun detachActivity() {
        activities--
        releaseIfUnused()
    }

    fun attachService(): RecognitionController? {
        service = controller != null
        return controller
    }

    fun detachService() {
        service = false
        releaseIfUnused()
    }

    private fun releaseIfUnused() {
        if (!service && activities == 0) {
            controller?.release()
            controller = null
        }
    }
}

class PoliceListeningService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null
    private var attached = false
    private var watching: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("police-listening", "警用电台播报", NotificationManager.IMPORTANCE_LOW))
        val resume = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 2, Intent(this, PoliceListeningService::class.java).setAction("STOP"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(this, "police-listening")
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("警用电台播报")
            .setContentText("正在监听，可在后台和熄屏时播报")
            .setContentIntent(resume)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止后台播报", stop).build())
            .build()
        try {
            val types = if (Build.VERSION.SDK_INT >= 30) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else if (Build.VERSION.SDK_INT >= 29) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else 0
            ServiceCompat.startForeground(this, 19841, notification, types)
        } catch (e: SecurityException) {
            android.util.Log.w("PoliceSpeech", "Cannot enable background audio", e)
            stopSelf()
            return START_NOT_STICKY
        }
        val repo = SettingsRepository(applicationContext)
        if (intent?.action == "STOP") {
            scope.launch {
                try { repo.update { it.copy(policeSpeechEnabled = false) } }
                finally { stopSelf() }
            }
            return START_NOT_STICKY
        }
        val controller = PhoneRecognitionSession.attachService()
        if (controller == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        attached = true
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GTAVIRadio:police-listening")
                .apply { setReferenceCounted(false); acquire() }
        }
        if (watching == null) watching = scope.launch {
            repo.settingsFlow.collect { settings ->
                if (!settings.policeSpeechEnabled || !settings.enablePolice) stopSelf()
                else controller.updateSettings(settings)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        if (attached) PhoneRecognitionSession.detachService()
        super.onDestroy()
    }
}
