package com.tiagoventura.ndiaio

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.init(this); Ndi.init(this); Finder.init(this); Engine.init(this)
    }
}

/** Mantém a câmara e o microfone ativos quando a app sai do ecrã durante a emissão. */
class StreamService : Service() {
    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (i?.action == STOP) { Engine.stop(); return START_NOT_STICKY }
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("live", t("Em emissão", "Live"), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, StreamService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "live").setSmallIcon(R.drawable.ic_stat).setOngoing(true)
            .setContentTitle(t("A emitir por NDI", "Streaming over NDI")).setContentText(Engine.state.value.source).setContentIntent(open)
            .addAction(Notification.Action.Builder(null, t("Parar", "Stop"), stop).build()).build()
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                if (Engine.hasMic()) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                startForeground(1, n, type)
            } else startForeground(1, n)
        } catch (e: Exception) { Log.w("NDI-AIO", "service: $e"); stopSelf() }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(i: Intent?) { Engine.stop() }

    companion object {
        private const val STOP = "stop"
        fun start(c: Context) { runCatching { c.startForegroundService(Intent(c, StreamService::class.java)) }.onFailure { Log.w("NDI-AIO", "service: $it") } }
        fun stop(c: Context) { c.stopService(Intent(c, StreamService::class.java)) }
    }
}
