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
import androidx.core.content.ContextCompat

/**
 * 음성 듣기 세션 관리 (v1.2.0):
 *
 * - SpeechRecognizer 는 반드시 메인 루퍼에서 생성·호출한다.
 * - 마이크를 쓰는 동안 VoiceMicForegroundService (foregroundServiceType="microphone") 를
 *   함께 띄워 Android 14+ / One UI 의 백그라운드 마이크 차단을 피한다.
 * - 에러는 조용히 삼키지 않고 텔레메트리(실시간 진단 스트립) + 실행 로그(중복 제거)에 남긴다.
 *   ERROR_CLIENT / ERROR_RECOGNIZER_BUSY / ERROR_SERVER_DISCONNECTED 는 정리 후 1.5초 뒤 재생성.
 * - 인식 결과는 후보 최대 5개 전부를 콜백으로 넘긴다.
 *
 * [1회성 모드 — 기존]
 * - 큐 소리/진동 → (가능하면) 블루투스 SCO 통신 장치 전환 → 한국어 SpeechRecognizer(부분 결과 포함) 시작
 * - 타임아웃(기본 6초) 또는 stopNow() 시 즉시 마이크·SCO 해제
 *
 * [상시 듣기 모드 — continuous]
 * - startContinuous() 로 시작. 콜 팝업이 없어도 SpeechRecognizer 를 계속 다시 켠다.
 * - 세션이 끝나면 짧은 지연(정상 400ms) 후 자동 재시작.
 * - 오류는 1.5초 지연 후 재시작(빠른 무한루프 방지).
 * - 재시작 동안에도 SCO/오디오 포커스/포그라운드 서비스는 유지하고, stopContinuous() 시 완전히 해제한다.
 */
class VoiceListenerManager(private val context: Context) {

    interface Callback {
        fun onHeard(text: String, isFinal: Boolean, candidates: List<String>)
        fun onFinished(reason: String, lastHeard: String)
    }

    private val appCtx: Context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val audioManager = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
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

    // 마이크 포그라운드 서비스 상태
    private var micServiceRequested = false

    // 상시 듣기 오류 로그 중복 방지
    private var lastLoggedErrCode = Int.MIN_VALUE
    private var lastLoggedErrAt = 0L

    val isListening: Boolean get() = listening
    val isContinuous: Boolean get() = continuous

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            main.post(block)
        }
    }

    // ------------------------------------------------------------ 1회성 듣기

    fun start(trigger: String, callback: Callback) = runOnMain {
        if (continuous) {
            // 상시 듣기 중에는 1회성 세션을 새로 열지 않는다
            continuousCallback = callback
            if (listening) activeCallback = callback
            return@runOnMain
        }
        if (listening) {
            activeCallback = callback
            return@runOnMain
        }
        sessionId++
        activeCallback = callback
        lastHeard = ""
        listening = true
        VoiceTelemetry.setSession(appCtx, true, false)
        VoiceTelemetry.setState(appCtx, VoiceTelemetry.KIND_STARTING, "시작 중…")
        ensureMicService()

        playCue()
        val scoReady = activateBluetoothSco()
        val startDelay = if (scoReady) 180L else 0L
        val mySession = sessionId

        main.postDelayed({
            if (listening && sessionId == mySession) beginRecognition(mySession)
        }, startDelay)

        val timeoutMs = Prefs.listenSeconds(appCtx) * 1000L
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
    fun stopNow() = runOnMain {
        if (continuous) {
            if (!listening) return@runOnMain
            endSession()
            VoiceTelemetry.setRms(appCtx, 0f)
            VoiceTelemetry.setState(appCtx, VoiceTelemetry.KIND_STARTING, "재시작 대기…")
            scheduleContinuousSession(RESTART_DELAY_NORMAL_MS)
            return@runOnMain
        }
        stopInternal()
    }

    // ------------------------------------------------------------ 상시 듣기

    /** 상시 듣기 시작. 이미 상시 듣기 중이면 콜백만 교체한다. */
    fun startContinuous(callback: Callback) = runOnMain {
        continuousCallback = callback
        if (continuous) {
            if (listening) activeCallback = callback
            return@runOnMain
        }
        stopInternal() // 남아 있는 1회성 세션 정리
        continuous = true
        VoiceTelemetry.setSession(appCtx, true, true)
        VoiceTelemetry.setState(appCtx, VoiceTelemetry.KIND_STARTING, "시작 중…")
        ensureMicService()
        playCue()
        val scoReady = activateBluetoothSco()
        scheduleContinuousSession(if (scoReady) 180L else 0L)
    }

    /** 상시 듣기 중지: 예약된 재시작 취소 + SpeechRecognizer·SCO·오디오 포커스 즉시 해제 */
    fun stopContinuous() = runOnMain {
        continuous = false
        continuousCallback = null
        stopInternal()
        VoiceTelemetry.setSession(appCtx, false, false)
        VoiceTelemetry.resetIdle(appCtx)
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
        runOnMain {
            if (!continuous || listening) return@runOnMain

            val available = isRecognitionAvailableNow()
            Log.i(TAG, "SpeechRecognizer.isRecognitionAvailable = $available")
            if (!available) {
                VoiceTelemetry.setRecognitionAvailable(appCtx, false)
                VoiceTelemetry.setError(appCtx, -1, "인식기 없음(RECOGNITION_UNAVAILABLE)")
                logContinuousErrorOnce(-1, "인식기 없음(RECOGNITION_UNAVAILABLE)")
                scheduleContinuousSession(RESTART_DELAY_ERROR_MS)
                return@runOnMain
            }

            sessionId++
            val mySession = sessionId
            listening = true
            lastHeard = ""
            activeCallback = continuousCallback
            VoiceTelemetry.setSession(appCtx, true, true)
            VoiceTelemetry.setState(appCtx, VoiceTelemetry.KIND_STARTING, "시작 중…")
            ensureMicService()
            try {
                val rec = SpeechRecognizer.createSpeechRecognizer(appCtx)
                recognizer = rec
                rec.setRecognitionListener(newListener(mySession, continuousMode = true))
                rec.startListening(buildIntent())
                Log.d(TAG, "Continuous SpeechRecognizer started (session=$mySession, sco=$scoOn)")
                // 응답 없이 멈춰 있는 경우를 대비한 안전 재시작 타이머
                val watchdog = Runnable {
                    if (continuous && listening && sessionId == mySession) {
                        Log.w(TAG, "Continuous session watchdog fired (session=$mySession)")
                        VoiceTelemetry.setError(
                            appCtx,
                            WATCHDOG_CODE,
                            "응답 없음(15초 타임아웃) — 재시작"
                        )
                        logContinuousErrorOnce(WATCHDOG_CODE, "응답 없음(15초 타임아웃) — 재시작")
                        finishContinuousSession(RESTART_DELAY_NORMAL_MS)
                    }
                }
                timeoutRunnable = watchdog
                main.postDelayed(watchdog, CONTINUOUS_WATCHDOG_MS)
            } catch (t: Throwable) {
                Log.w(TAG, "Continuous recognition start failed: ${t.javaClass.simpleName}: ${t.message}")
                VoiceTelemetry.setError(appCtx, -2, "시작 실패: ${t.javaClass.simpleName}")
                logContinuousErrorOnce(-2, "시작 실패: ${t.javaClass.simpleName}")
                finishContinuousSession(RESTART_DELAY_ERROR_MS)
            }
        }
    }

    /**
     * 상시 듣기 세션 종료 → SCO/포커스/포그라운드 서비스는 유지한 채 지연 후 자동 재시작.
     * 세션마다 onFinished 를 부르지 않으므로 실행 로그가 소음으로 차지 않는다.
     */
    private fun finishContinuousSession(nextDelayMs: Long) {
        if (!continuous) return
        endSession()
        VoiceTelemetry.setRms(appCtx, 0f)
        VoiceTelemetry.setState(appCtx, VoiceTelemetry.KIND_STARTING, "재시작 대기…")
        scheduleContinuousSession(nextDelayMs)
    }

    fun release() = runOnMain {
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
        runOnMain {
            if (!listening || sessionId != mySession) return@runOnMain
            val available = isRecognitionAvailableNow()
            Log.i(TAG, "SpeechRecognizer.isRecognitionAvailable = $available")
            if (!available) {
                VoiceTelemetry.setRecognitionAvailable(appCtx, false)
                finishWith("음성인식 불가: 기기에 음성인식 서비스가 없습니다", lastHeard)
                return@runOnMain
            }
            try {
                val rec = SpeechRecognizer.createSpeechRecognizer(appCtx)
                recognizer = rec
                rec.setRecognitionListener(newListener(mySession, continuousMode = false))
                rec.startListening(buildIntent())
                Log.d(TAG, "SpeechRecognizer started (session=$mySession, sco=$scoOn)")
            } catch (t: Throwable) {
                finishWith("음성인식 시작 실패: ${t.message ?: t.javaClass.simpleName}", lastHeard)
            }
        }
    }

    private fun isRecognitionAvailableNow(): Boolean {
        return try {
            val ok = SpeechRecognizer.isRecognitionAvailable(appCtx)
            VoiceTelemetry.setRecognitionAvailable(appCtx, ok)
            ok
        } catch (_: Throwable) {
            false
        }
    }

    private fun newListener(mySession: Int, continuousMode: Boolean): RecognitionListener =
        object : RecognitionListener {
            private fun alive(): Boolean =
                if (continuousMode) continuous && listening && sessionId == mySession
                else listening && sessionId == mySession

            override fun onReadyForSpeech(params: Bundle?) {
                if (!alive()) return
                VoiceTelemetry.setState(appCtx, VoiceTelemetry.KIND_READY, "준비됨(말씀하세요)")
            }

            override fun onBeginningOfSpeech() {
                if (!alive()) return
                VoiceTelemetry.setState(appCtx, VoiceTelemetry.KIND_SPEECH, "말소리 감지 중")
            }

            override fun onRmsChanged(rmsdB: Float) {
                if (!alive()) return
                VoiceTelemetry.setRms(appCtx, rmsdB)
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                if (!alive()) return
                VoiceTelemetry.setState(appCtx, VoiceTelemetry.KIND_PROCESSING, "인식 중…")
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onPartialResults(partialResults: Bundle?) {
                if (!alive()) return
                val cands = allCandidates(partialResults)
                if (cands.isEmpty()) return
                val primary = cands.first()
                lastHeard = primary
                VoiceTelemetry.setHeard(appCtx, cands.joinToString(" / "))
                activeCallback?.onHeard(primary, false, cands)
            }

            override fun onResults(results: Bundle?) {
                if (!alive()) return
                val cands = allCandidates(results)
                if (cands.isNotEmpty()) {
                    val primary = cands.first()
                    lastHeard = primary
                    VoiceTelemetry.setHeard(appCtx, cands.joinToString(" / "))
                    activeCallback?.onHeard(primary, true, cands)
                }
                // onHeard 안에서 매칭이 실행되면 세션이 이미 바뀐다 → 중복 재시작 방지
                if (!alive()) return
                if (continuousMode) {
                    finishContinuousSession(RESTART_DELAY_NORMAL_MS)
                } else {
                    finishWith("인식 종료(일치 없음): ${lastHeard.ifBlank { "-" }}", lastHeard)
                }
            }

            override fun onError(error: Int) {
                if (!alive()) return
                val label = errorLabel(error)
                VoiceTelemetry.setError(appCtx, error, label)
                Log.w(
                    TAG,
                    "SpeechRecognizer onError: $label (session=$mySession, continuous=$continuousMode)"
                )
                if (continuousMode) {
                    logContinuousErrorOnce(error, label)
                    if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                        // 마이크 권한이 사라진 경우: 재시작 루프 대신 상시 듣기 자체를 중지
                        Log.w(TAG, "Continuous listen stopped: insufficient permissions")
                        continuous = false
                        endSession()
                        releaseAudio()
                        VoiceTelemetry.setSession(appCtx, false, false)
                        VoiceTelemetry.resetIdle(appCtx)
                        stopMicService()
                        val cb = continuousCallback
                        continuousCallback = null
                        cb?.onFinished("음성인식 종료: $label", lastHeard)
                        return
                    }
                    val delay = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> RESTART_DELAY_NORMAL_MS
                        SpeechRecognizer.ERROR_CLIENT,
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> RESTART_DELAY_ERROR_MS
                        else -> RESTART_DELAY_ERROR_MS
                    }
                    // ERROR_CLIENT / BUSY / SERVER_DISCONNECTED 등: endSession 이 인식기를
                    // 완전히 destroy 한 뒤 1.5초 뒤 새로 생성한다.
                    finishContinuousSession(delay)
                } else {
                    finishWith("음성인식 종료: $label", lastHeard)
                }
            }
        }

    private fun buildIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, MAX_CANDIDATES)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appCtx.packageName)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 700L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 3000L)
            // 오프라인 강제 안 함 — 한국어 오프라인 팩이 없어도 기기가 최적 인식기를 고르게 한다
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
        }

    /** 인식 후보 최대 5개 전부 (정규화 중복 제거) */
    private fun allCandidates(bundle: Bundle?): List<String> {
        val list = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?: return emptyList()
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        for (s in list) {
            val t = s?.trim().orEmpty()
            if (t.isEmpty()) continue
            val key = TextMatch.normalize(t)
            if (seen.add(key)) out.add(t)
            if (out.size >= MAX_CANDIDATES) break
        }
        return out
    }

    private fun finishWith(reason: String, heard: String) {
        if (!listening) return
        val cb = activeCallback
        stopInternal()
        cb?.onFinished(reason, heard)
    }

    private fun destroyRecognizer(rec: SpeechRecognizer?) {
        if (rec == null) return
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

    /** 현재 인식 세션만 정리(SpeechRecognizer 해제). SCO/오디오 포커스/포그라운드 서비스는 건드리지 않는다. */
    private fun endSession() {
        listening = false
        sessionId++
        timeoutRunnable?.let { main.removeCallbacks(it) }
        timeoutRunnable = null
        val rec = recognizer
        recognizer = null
        destroyRecognizer(rec)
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
        if (!continuous) {
            stopMicService()
            VoiceTelemetry.setSession(appCtx, false, false)
            VoiceTelemetry.resetIdle(appCtx)
        }
    }

    // --------------------------------------------------- 포그라운드 마이크 서비스

    private fun ensureMicService() {
        if (micServiceRequested) return
        if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            VoiceTelemetry.setFgsNote(appCtx, "알림 서비스 대기 — 마이크 권한 필요")
            return
        }
        try {
            val i = Intent(appCtx, VoiceMicForegroundService::class.java)
            ContextCompat.startForegroundService(appCtx, i)
            micServiceRequested = true
            VoiceTelemetry.setFgsNote(appCtx, "알림 서비스 시작 요청…")
            Log.d(TAG, "Requested VoiceMicForegroundService")
        } catch (t: Throwable) {
            micServiceRequested = false
            VoiceTelemetry.setFgsNote(appCtx, "알림 서비스 시작 실패: ${t.javaClass.simpleName}")
            Log.w(TAG, "Could not start VoiceMicForegroundService: ${t.message}")
        }
    }

    private fun stopMicService() {
        if (!micServiceRequested) return
        try {
            appCtx.stopService(Intent(appCtx, VoiceMicForegroundService::class.java))
        } catch (_: Throwable) {
        }
        micServiceRequested = false
        VoiceTelemetry.setFgsNote(appCtx, "알림 서비스 OFF")
        Log.d(TAG, "Stopped VoiceMicForegroundService")
    }

    /** 상시 듣기 중 반복되는 같은 오류는 30초에 1번만 실행 로그에 남긴다. */
    private fun logContinuousErrorOnce(code: Int, label: String) {
        val now = System.currentTimeMillis()
        if (code == lastLoggedErrCode && now - lastLoggedErrAt < ERROR_LOG_DEDUP_MS) return
        lastLoggedErrCode = code
        lastLoggedErrAt = now
        try {
            LogStore.add(
                appCtx,
                LogEntry(
                    time = now,
                    packageName = "",
                    trigger = "상시 듣기",
                    heard = lastHeard.ifBlank { "(들린 말 없음)" },
                    matchedText = "-",
                    action = "음성인식 오류",
                    method = "-",
                    bounds = "-",
                    success = false,
                    note = label
                )
            )
        } catch (_: Throwable) {
        }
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
                val granted = appCtx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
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
        if (Prefs.cueSound(appCtx)) {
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
        if (Prefs.cueVibrate(appCtx)) {
            try {
                val vib: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    (appCtx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    appCtx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                }
                vib?.vibrate(VibrationEffect.createOneShot(70, VibrationEffect.DEFAULT_AMPLITUDE))
            } catch (_: Throwable) {
            }
        }
    }

    /** 실시간 진단 스트립·실행 로그용: ERROR_NO_MATCH(7) · 일치하는 말 없음 */
    private fun errorLabel(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "ERROR_AUDIO(3) · 오디오 오류"
        SpeechRecognizer.ERROR_CLIENT -> "ERROR_CLIENT(5) · 클라이언트 오류"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "ERROR_INSUFFICIENT_PERMISSIONS(9) · 마이크 권한 없음"
        SpeechRecognizer.ERROR_NETWORK -> "ERROR_NETWORK(2) · 네트워크 오류"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ERROR_NETWORK_TIMEOUT(1) · 네트워크 시간초과"
        SpeechRecognizer.ERROR_NO_MATCH -> "ERROR_NO_MATCH(7) · 일치하는 말 없음"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "ERROR_RECOGNIZER_BUSY(8) · 인식기 사용 중"
        SpeechRecognizer.ERROR_SERVER -> "ERROR_SERVER(4) · 서버 오류"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ERROR_SPEECH_TIMEOUT(6) · 말소리 없음"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "ERROR_TOO_MANY_REQUESTS(10) · 요청 과다"
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "ERROR_SERVER_DISCONNECTED(11) · 서버 연결 끊김"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "ERROR_LANGUAGE_NOT_SUPPORTED(12) · 언어 미지원"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "ERROR_LANGUAGE_UNAVAILABLE(13) · 언어 사용 불가"
        else -> "ERROR_UNKNOWN($error)"
    }

    /** 기존 호환용 짧은 이름 (사용처가 있으면 유지) */
    private fun errorName(error: Int): String = errorLabel(error)

    companion object {
        private const val TAG = "VoiceTouch"

        /** 정상 종료/매칭 직후 자동 재시작 지연 */
        private const val RESTART_DELAY_NORMAL_MS = 400L

        /** ERROR_CLIENT / ERROR_RECOGNIZER_BUSY / ERROR_SERVER_DISCONNECTED 등 오류 후 재생성 지연 */
        private const val RESTART_DELAY_ERROR_MS = 1500L

        /** Recognizer 가 아무 콜백도 주지 않고 멈춰 있을 때 안전 재시작까지의 시간 */
        private const val CONTINUOUS_WATCHDOG_MS = 15000L

        private const val MAX_CANDIDATES = 5

        private const val ERROR_LOG_DEDUP_MS = 30_000L

        private const val WATCHDOG_CODE = -3
    }
}
