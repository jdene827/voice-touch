package com.jdene.voicetouch

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * 실시간 마이크 진단 텔레메트리.
 *
 * VoiceListenerManager(접근성 서비스)가 인식기 상태·RMS dB·마지막으로 들린 원문·에러를
 * 여기 기록하면, MainActivity 가 브로드캐스트를 받아 "상시 듣기" 스위치 아래의
 * 실시간 진단 스트립(상태 · dB 막대 · 마지막 들린 말)에 바로 표시한다.
 */
object VoiceTelemetry {
    const val ACTION_TELEMETRY = "com.jdene.voicetouch.TELEMETRY"

    const val KIND_IDLE = "idle"
    const val KIND_STARTING = "starting"
    const val KIND_READY = "ready"
    const val KIND_SPEECH = "speech"
    const val KIND_PROCESSING = "processing"
    const val KIND_ERROR = "error"

    @Volatile var kind: String = KIND_IDLE
    @Volatile var stateText: String = "대기"
    @Volatile var rmsdB: Float = 0f
    @Volatile var lastHeardRaw: String = ""
    @Volatile var lastErrorLabel: String = ""
    @Volatile var lastErrorCode: Int = 0
    @Volatile var recognitionAvailable: Boolean? = null
    @Volatile var fgsNote: String = "알림 서비스 OFF"
    @Volatile var listening: Boolean = false
    @Volatile var continuous: Boolean = false

    private const val RMS_BROADCAST_MIN_MS = 120L
    private val main = Handler(Looper.getMainLooper())
    private var lastRmsBroadcastAt = 0L
    private var rmsPending = false

    fun setState(ctx: Context?, kind: String, text: String) {
        this.kind = kind
        this.stateText = text
        if (ctx != null) broadcast(ctx)
    }

    fun setRms(ctx: Context?, db: Float) {
        rmsdB = if (db.isNaN()) 0f else db.coerceIn(0f, 10f)
        rmsPending = false
        if (ctx == null) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRmsBroadcastAt >= RMS_BROADCAST_MIN_MS) {
            lastRmsBroadcastAt = now
            broadcast(ctx)
        } else if (!rmsPending) {
            rmsPending = true
            main.postDelayed({
                rmsPending = false
                lastRmsBroadcastAt = SystemClock.elapsedRealtime()
                broadcast(ctx)
            }, RMS_BROADCAST_MIN_MS)
        }
    }

    fun setHeard(ctx: Context?, raw: String) {
        lastHeardRaw = raw
        if (ctx != null) broadcast(ctx)
    }

    fun setError(ctx: Context?, code: Int, label: String) {
        lastErrorCode = code
        lastErrorLabel = label
        kind = KIND_ERROR
        stateText = "에러: $label"
        rmsdB = 0f
        if (ctx != null) broadcast(ctx)
    }

    fun setSession(ctx: Context?, active: Boolean, continuous: Boolean) {
        listening = active
        this.continuous = continuous
        if (ctx != null) broadcast(ctx)
    }

    fun setRecognitionAvailable(ctx: Context?, available: Boolean) {
        recognitionAvailable = available
        if (ctx != null) broadcast(ctx)
    }

    fun setFgsNote(ctx: Context?, note: String) {
        fgsNote = note
        if (ctx != null) broadcast(ctx)
    }

    fun resetIdle(ctx: Context?) {
        kind = KIND_IDLE
        stateText = "대기"
        rmsdB = 0f
        if (ctx != null) broadcast(ctx)
    }

    private fun broadcast(ctx: Context) {
        try {
            ctx.sendBroadcast(Intent(ACTION_TELEMETRY).setPackage(ctx.packageName))
        } catch (_: Throwable) {
        }
    }
}
