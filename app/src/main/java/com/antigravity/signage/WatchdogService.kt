package com.antigravity.signage

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

// Mantém o processo do player com prioridade alta e reabre o app se ele ficar fora da tela por muito tempo
class WatchdogService : Service() {

    companion object {
        private const val TAG = "SignageWatchdog"
        private const val CHANNEL_ID = "signage_watchdog"
        private const val CHECK_INTERVAL_MS = 30_000L
        private const val RELAUNCH_AFTER_MS = 3 * 60_000L

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, WatchdogService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Não foi possível iniciar o vigia", e)
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var backgroundSince = 0L

    private val check = object : Runnable {
        override fun run() {
            if (MainActivity.inForeground) {
                backgroundSince = 0L
            } else {
                val now = SystemClock.elapsedRealtime()
                if (backgroundSince == 0L) {
                    backgroundSince = now
                } else if (now - backgroundSince >= RELAUNCH_AFTER_MS) {
                    Log.w(TAG, "Player fora da tela, reabrindo")
                    try {
                        startActivity(Intent(this@WatchdogService, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (e: Exception) {
                        Log.w(TAG, "Android bloqueou a reabertura", e)
                    }
                    backgroundSince = now
                }
            }
            handler.postDelayed(this, CHECK_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Player ativo", NotificationManager.IMPORTANCE_MIN)
            )
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Digital Signage Pro")
            .setContentText("Player em execução")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .build()
        startForeground(1, notification)
        handler.postDelayed(check, CHECK_INTERVAL_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
