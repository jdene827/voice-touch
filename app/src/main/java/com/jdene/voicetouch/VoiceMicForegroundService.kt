package com.jdene.voicetouch

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * Android 14+ (Galaxy S24 Ultra / One UI) 마이크 전용 포그라운드 서비스.
 *
 * 접근성 서비스 안에서만 SpeechRecognizer 를 돌리면 One UI 가 백그라운드 마이크를
 * 조용히 막아 "아예 반응 없음"이 된다. 마이크를 쓰는 동안 이 서비스를
 * foregroundServiceType="microphone" 으로 띄워 두면 OS 가 마이크 접근을 허용한다.
 *
 * - 상시 듣기: 켜져 있는 동안 계속 유지
 * - 1회성 자동 듣기: 듣는 세션 동안만 유지
 */
class VoiceMicForegroundService : Service() {

    companion object {
        private const val TAG = "VoiceTouch"
        const val CHANNEL_ID = "voice_touch_mic"
        const val NOTIF_ID = 7101
        const val ACTION_STOP = "com.jdene.voicetouch.FGS_STOP"
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Throwable) {
            }
            stopSelf()
            return START_NOT_STICKY
        }
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (t: Throwable) {
            // RECORD_AUDIO 권한 없음 / 백그라운드 시작 제한 등 — 크래시 없이 진단만 남긴다
            Log.w(TAG, "startForeground(microphone) failed: ${t.javaClass.simpleName}: ${t.message}")
            VoiceTelemetry.setFgsNote(this, "알림 서비스 시작 실패: ${t.javaClass.simpleName}")
            stopSelf()
            return START_NOT_STICKY
        }
        VoiceTelemetry.setFgsNote(this, "알림 서비스 ON (알림: 말로 터치 · 음성 감지 중)")
        Log.d(TAG, "Foreground mic service started")
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Log.d(TAG, "Foreground mic service destroyed")
        super.onDestroy()
    }

    private fun createChannel() {
        try {
            val mgr = getSystemService(NotificationManager::class.java) ?: return
            if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
            val ch = NotificationChannel(
                CHANNEL_ID,
                "음성 감지 (마이크 사용 중)",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "말로 터치가 마이크로 듣는 동안 표시되는 알림"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            mgr.createNotificationChannel(ch)
        } catch (_: Throwable) {
        }
    }

    private fun buildNotification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_mic_notify)
        .setContentTitle("말로 터치 · 음성 감지 중")
        .setContentText("마이크 사용 중 — 말하면 화면의 버튼을 찾아 클릭합니다")
        .setOngoing(true)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setContentIntent(
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        .build()
}
