package com.jdene.voicetouch

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * 음성 듣기 세션 관리:
 *
 * [1회성 모드 — 기존]
 * - 큐 소리/진동 → (가능하면) 블루투스 SCO 통신 장치 전환 → 한국어 SpeechRecognizer(부분 결과 포함) 시작
 * - 타임아웃(기본 6초) 또는 stopNow() 시 즉시 마이크·SCO 해제
 *
 * [상시 듣기 모드 — continuous]
 * - startContinuous() 로 시작. 콜 팝업이 없어도 SpeechRecognizer 를 계속 다시 켠다.
 * - 세션이 끝나면(매칭 후 클릭/스와이프, onResults, ERROR_NO_MATCH, ERROR_SPEECH_TIMEOUT)
 *   짧은 지연(정상 400ms) 후 자동 재시작.
 * - ERROR_RECOGNIZER_BUSY 등 오류는 1.2초 지연 후 재시작(빠른 무한루프 방지).
 * - 재시작 동안에도 SCO/오디오 포커스는 유지하고, stopContinuous() 시 완전히 해제한다.
 */
class VoiceListenerManager(private val context: Context) {

    interface Callback {
        fun onHeard(text: String, isFinal: Boolean)
        fun onFinished(reason: String, lastHeard: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var recognizer: SpeechRecognizer? = null
    private var activeCallback: Callback? = null
    private var sessionId = 0
    private var listening = false
    private var lastHeard = ""
    private var timeoutRunnable: Runnable? = null
    private var restartRunnable: Runnable? = null
    private var activeDevice: AudioDeviceInfo? = null
    private var scoOn = false
    private var focusRequest: AudioFocusRequest? = null
    private var tone: ToneGenerator? = null

    // 상시 듣기 상태
    private var continuous = false
    private var continuousCallback: Callback? = null

    val isListening: Boolean get() = listening
    val isContinuous: Boolean get() = continuous

    // ------------------------------------------------------------ 1회성 듣기

    fun start(trigger: String, callback: Callback) {
        if (continuous) {
            // 상시 듣기 중에는 1회성 세션을 새로 열지 않는다
            continuousCallback = callback
            if (listening) activeCallback = callback
            return
        }
        if (listening) {
            activeCallback = callback
            return
        }
        sessionId++
        activeCallback = callback
        lastHeard = ""
        listening = true

        playCue()
        val scoReady = activateBluetoothSco()
        val startDelay = if (scoReady) 180L else 0L
        val mySession = sessionId

        main.postDelayed({
            if (listening && sessionId == mySession) beginRecognition(mySession)
        }, startDelay)

        val timeoutMs = Prefs.listenSeconds(context) * 1000L
        val runnable = Runnable {
            if (listening && sessionId == mySession) {
                finishWith("⏱ ${timeoutMs / 1000}초 동안 듣고 종료(일치 없음)", lastHeard)
            }
        }
        timeoutRunnable = runnable
        main.postDelayed(runnable, startDelay + timeoutMs + 400L)
    }

    /**
     * 매칭 성공 직후 호출.
     * - 1회성 모드: 추가 콜백 없이 즉시 마이크·SCO 해제
     * - 상시 듣기 모드: 현재 세션만 끝내고 약 400ms 뒤 자동 재시작 (SCO/포커스 유지)
     */
    fun stopNow() {
        if (continuous) {
            if (!listening) return
            endSession()
            scheduleContinuousSession(RESTART_DELAY_NORMAL_MS)
            return
        }
        stopInternal()
    }

    // ------------------------------------------------------------ 상시 듣기

    /** 상시 듣기 시작. 이미 상시 듣기 중이면 콜백만 교체한다. */
    fun startContinuous(callback: Callback) {
        continuousCallback = callback
        if (continuous) {
            if (listening) activeCallback = callback
            return
        }
        stopInternal() // 남아 있는 1회성 세션 정리
        continuous = true
        playCue()
        val scoReady = activateBluetoothSco()
        val startDelay = if (scoReady) 180L else 0L
        scheduleContinuousSession(startDelay)
    }

    /** 상시 듣기 중지: 예약된 재시작 취소 + SpeechRecognizer·SCO·오디오 포커스 즉시 해제 */
    fun stopContinuous() {
        continuous = false
        continuousCallback = null
        stopInternal()
    }

    private fun scheduleContinuousSession(delayMs: Long) {
        if (!continuous) return
        restartRunnable?.let { main.removeCallbacks(it) }
        val runnable = Runnable {
            restartRunnable = null
            if (continuous) beginContinuousSession()
        }
        restartRunnable = runnable
        main.postDelayed(runnable, delayMs.coerceAtLeast(0L))
    }

    private fun beginContinuousSession() {
        if (!continuous || listening) return
        sessionId++
        val mySession = sessionId
        listening = true
        lastHeard = ""
        activeCallback = continuousCallback
        try {
            val rec = SpeechRecognizer.createSpeechRecognizer(context)
            recognizer = rec
            rec.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}

                override fun onPartialResults(partialResults: Bundle?) {
                    if (!continuous || !listening || sessionId != mySession) return
                    val text = firstResult(partialResults)
                    if (text.isNotBlank()) {
                        lastHeard = text
                        activeCallback?.onHeard(text, false)
                    }
                }

                override fun onResults(results: Bundle?) {
                    if (!continuous || !listening || sessionId != mySession) return
                    val text = firstResult(results)
                    if (text.isNotBlank()) {
                        lastHeard = text
                        activeCallback?.onHeard(text, true)
                    }
                    // onHeard 안에서 매칭이 실행되면 세션이 이미 바뀐다 → 중복 재시작 방지
                    if (!continuous || !listening || sessionId != mySession) return
                    finishContinuousSession(RESTART_DELAY_NORMAL_MS)
                }

                override fun onError(error: Int) {
                    if (!continuous || !listening || sessionId != mySession) return
                    if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                        // 마이크 권한이 사라진 경우: 재시작 루프 대신 상시 듣기 자체를 중지
                        Log.w(TAG, "Continuous listen stopped: insufficient permissions")
                        continuous = false
                        endSession()
                        releaseAudio()
                        val cb = continuousCallback
                        continuousCallback = null
                        cb?.onFinished("음성인식 종료: ${errorName(error)}", lastHeard)
                        return
                    }
                    val delay = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> RESTART_DELAY_NORMAL_MS
                        else -> RESTART_DELAY_ERROR_MS
                    }
                    finishContinuousSession(delay)
                }
            })
            rec.startListening(buildIntent())
            Log.d(TAG, "Continuous SpeechRecognizer started (session=$mySession, sco=$scoOn)")
            // 응답 없이 멈춰 있는 경우를 대비한 안전 재시작 타이머
            val watchdog = Runnable {
                if (continuous && listening && sessionId == mySession) {
                    Log.w(TAG, "Continuous session watchdog fired (session=$mySession)")
                    finishContinuousSession(RESTART_DELAY_NORMAL_MS)
                }
            }
            timeoutRunnable = watchdog
            main.postDelayed(watchdog, CONTINUOUS_WATCHDOG_MS)
        } catch (t: Throwable) {
            Log.w(TAG, "Continuous recognition start failed: ${t.message}")
            finishContinuousSession(RESTART_DELAY_ERROR_MS)
        }
    }

    /**
     * 상시 듣기 세션 종료 → SCO/포커스는 유지한 채 지연 후 자동 재시작.
     * 세션마다 onFinished 를 부르지 않으므로 실행 로그가 소음으로 차지 않는다.
     */
    private fun finishContinuousSession(nextDelayMs: Long) {
        if (!continuous) return
        endSession()
        scheduleContinuousSession(nextDelayMs)
    }

    fun release() {
        continuous = false
        continuousCallback = null
        stopInternal()
        try {
            tone?.release()
        } catch (_: Throwable) {
        }
        tone = null
    }

    private fun beginRecognition(mySession: Int) {
        if (!listening || sessionId != mySession) return
        try {
            val rec = SpeechRecognizer.createSpeechRecognizer(context)
            recognizer = rec
            rec.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}

                override fun onPartialResults(partialResults: Bundle?) {
                    if (!listening || sessionId != mySession) return
                    val text = firstResult(partialResults)
                    if (text.isNotBlank()) {
                        lastHeard = text
                        activeCallback?.onHeard(text, false)
                    }
                }

                override fun onResults(results: Bundle?) {
                    if (!listening || sessionId != mySession) return
                    val text = firstResult(results)
                    if (text.isNotBlank()) {
                        lastHeard = text
                        activeCallback?.onHeard(text, true)
                    }
                }

                override fun onError(error: Int) {
                    if (!listening || sessionId != mySession) return
                    finishWith("음성인식 종료: ${errorName(error)}", lastHeard)
                }
            })
            rec.startListening(buildIntent())
            Log.d(TAG, "SpeechRecognizer started (session=$mySession, sco=$scoOn)")
        } catch (t: Throwable) {
            finishWith("음성인식 시작 실패: ${t.message ?: t.javaClass.simpleName}", lastHeard)
        }
    }

    private fun buildIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 700L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 450L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 600L)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
        }

    private fun firstResult(bundle: Bundle?): String {
        val list = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return ""
        return list.firstOrNull { it.isNotBlank() }?.trim() ?: ""
    }

    private fun finishWith(reason: String, heard: String) {
        if (!listening) return
        val cb = activeCallback
        stopInternal()
        cb?.onFinished(reason, heard)
    }

    /** 현재 인식 세션만 정리(SpeechRecognizer 해제). SCO/오디오 포커스는 건드리지 않는다. */
    private fun endSession() {
        listening = false
        sessionId++
        timeoutRunnable?.let { main.removeCallbacks(it) }
        timeoutRunnable = null
        val rec = recognizer
        recognizer = null
        if (rec != null) {
            try {
                rec.stopListening()
            } catch (_: Throwable) {
            }
            try {
                rec.cancel()
            } catch (_: Throwable) {
            }
            try {
                rec.destroy()
            } catch (_: Throwable) {
            }
        }
        activeCallback = null
    }

    private fun stopInternal() {
        restartRunnable?.let { main.removeCallbacks(it) }
        restartRunnable = null
        val anythingActive = listening || recognizer != null || scoOn ||
            focusRequest != null || timeoutRunnable != null
        endSession()
        if (anythingActive) releaseAudio()
        activeCallback = null
    }

    @SuppressLint("MissingPermission")
    private fun activateBluetoothSco(): Boolean {
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener { }
                .build()
            audioManager.requestAudioFocus(req)
            focusRequest = req
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val granted = context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                    PackageManager.PERMISSION_GRANTED
                if (granted) {
                    val sco = audioManager.availableCommunicationDevices
                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                    if (sco != null) {
                        val ok = audioManager.setCommunicationDevice(sco)
                        if (ok) {
                            activeDevice = sco
                            scoOn = true
                            return true
                        }
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                if (audioManager.isBluetoothScoAvailableOffCall) {
                    @Suppress("DEPRECATION")
                    audioManager.startBluetoothSco()
                    @Suppress("DEPRECATION")
                    audioManager.isBluetoothScoOn = true
                    scoOn = true
                    return true
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "SCO activate failed: ${t.message}")
        }
        return false
    }

    private fun releaseAudio() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
            }
        } catch (_: Throwable) {
        }
        try {
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Throwable) {
        }
        focusRequest?.let {
            try {
                audioManager.abandonAudioFocusRequest(it)
            } catch (_: Throwable) {
            }
        }
        focusRequest = null
        activeDevice = null
        scoOn = false
    }

    private fun playCue() {
        if (Prefs.cueSound(context)) {
            try {
                val t = ToneGenerator(AudioManager.STREAM_MUSIC, 70)
                tone = t
                t.startTone(ToneGenerator.TONE_PROP_BEEP2, 120)
                main.postDelayed({
                    try {
                        t.release()
                    } catch (_: Throwable) {
                    }
                    if (tone === t) tone = null
                }, 400L)
            } catch (_: Throwable) {
            }
        }
        if (Prefs.cueVibrate(context)) {
            try {
                val vib: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                }
                vib?.vibrate(VibrationEffect.createOneShot(70, VibrationEffect.DEFAULT_AMPLITUDE))
            } catch (_: Throwable) {
            }
        }
    }

    private fun errorName(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "오디오 오류"
        SpeechRecognizer.ERROR_CLIENT -> "클라이언트 오류"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "마이크 권한 없음"
        SpeechRecognizer.ERROR_NETWORK -> "네트워크 오류"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "네트워크 시간초과"
        SpeechRecognizer.ERROR_NO_MATCH -> "일치하는 말 없음"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "인식기 사용 중"
        SpeechRecognizer.ERROR_SERVER -> "서버 오류"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "말소리 없음"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "요청 과다"
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "서버 연결 끊김"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "언어 미지원"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "언어 사용 불가"
        else -> "코드 $error"
    }

    companion object {
        private const val TAG = "VoiceTouch"

        /** 정상 종료/매칭 직후 자동 재시작 지연 */
        private const val RESTART_DELAY_NORMAL_MS = 400L

        /** ERROR_RECOGNIZER_BUSY 등 오류 후 자동 재시작 지연 (빠른 무한루프 방지) */
        private const val RESTART_DELAY_ERROR_MS = 1200L

        /** Recognizer 가 아무 콜백도 주지 않고 멈춰 있을 때 안전 재시작까지의 시간 */
        private const val CONTINUOUS_WATCHDOG_MS = 15000L
    }
}
