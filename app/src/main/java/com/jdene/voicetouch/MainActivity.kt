package com.jdene.voicetouch

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

class MainActivity : AppCompatActivity() {

    private lateinit var statusDot: View
    private lateinit var statusTitle: TextView
    private lateinit var statusSub: TextView
    private lateinit var modeStatus: TextView

    private lateinit var swContinuous: MaterialSwitch
    private var suppressContinuousCallback = false

    // 실시간 마이크 진단 스트립
    private lateinit var diagState: TextView
    private lateinit var diagRmsBar: ProgressBar
    private lateinit var diagRmsValue: TextView
    private lateinit var diagHeard: TextView
    private lateinit var diagAvailable: TextView

    private lateinit var rowAccess: TextView
    private lateinit var btnAccess: MaterialButton
    private lateinit var rowMic: TextView
    private lateinit var btnMic: MaterialButton
    private lateinit var rowBt: TextView
    private lateinit var btnBt: MaterialButton

    private lateinit var etTriggers: TextInputEditText
    private lateinit var etAccept: TextInputEditText
    private lateinit var etReject: TextInputEditText
    private lateinit var spListen: Spinner
    private lateinit var swSound: MaterialSwitch
    private lateinit var swVibrate: MaterialSwitch
    private lateinit var swAlias: MaterialSwitch
    private lateinit var logsContainer: LinearLayout

    private val listenOptions = intArrayOf(4, 6, 8, 10)

    private val logReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            renderLogs()
        }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            renderStatus()
        }
    }

    private val telemetryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            renderTelemetry()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildContent())
        loadSettings()
        renderStatus()
        renderTelemetry()
        renderLogs()
    }

    override fun onStart() {
        super.onStart()
        try {
            ContextCompat.registerReceiver(
                this,
                logReceiver,
                IntentFilter(LogStore.ACTION_LOG_UPDATED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (_: Throwable) {
        }
        try {
            ContextCompat.registerReceiver(
                this,
                stateReceiver,
                IntentFilter(VoiceTouchAccessibilityService.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (_: Throwable) {
        }
        try {
            ContextCompat.registerReceiver(
                this,
                telemetryReceiver,
                IntentFilter(VoiceTelemetry.ACTION_TELEMETRY),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (_: Throwable) {
        }
    }

    override fun onStop() {
        try {
            unregisterReceiver(logReceiver)
        } catch (_: Throwable) {
        }
        try {
            unregisterReceiver(stateReceiver)
        } catch (_: Throwable) {
        }
        try {
            unregisterReceiver(telemetryReceiver)
        } catch (_: Throwable) {
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (::statusTitle.isInitialized) {
            VoiceTouchAccessibilityService.instance?.syncContinuousMode()
            renderStatus()
            renderTelemetry()
            renderLogs()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        VoiceTouchAccessibilityService.instance?.syncContinuousMode()
        renderStatus()
        renderTelemetry()
    }

    // ------------------------------------------------------------------ UI Build

    private fun col(id: Int): Int = ContextCompat.getColor(this, id)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun circle(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun tv(text: String, size: Float = 13f, color: Int = 0, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(if (color != 0) color else col(R.color.text_secondary))
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun btn(
        text: String,
        styleAttr: Int = com.google.android.material.R.attr.materialButtonStyle,
        onClick: () -> Unit
    ): MaterialButton = MaterialButton(this, null, styleAttr).apply {
        this.text = text
        setAllCaps(false)
        textSize = 13f
        setOnClickListener { onClick() }
    }

    private fun addButton(parent: LinearLayout, b: MaterialButton) {
        parent.addView(
            b,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        )
    }

    private fun makeCard(title: String): Pair<MaterialCardView, LinearLayout> {
        val card = MaterialCardView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
            radius = dp(20).toFloat()
            setCardBackgroundColor(col(R.color.surface))
            strokeColor = col(R.color.surface_variant)
            strokeWidth = dp(1)
            setContentPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(
            box,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        box.addView(
            tv(title, 16f, col(R.color.text_primary), true).apply {
                setPadding(0, 0, 0, dp(8))
            }
        )
        return card to box
    }

    private fun buildContent(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(col(R.color.bg))
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(24), dp(18), dp(28))
        }
        scroll.addView(root)

        root.addView(tv("Voice Touch", 28f, col(R.color.text_primary), true))
        root.addView(
            tv("말로 터치 — 화면에 보이는 글자를 말로 찾아 클릭·슬라이드", 13f)
                .apply { setPadding(0, dp(4), 0, dp(18)) }
        )

        // ---- 마스터 상태 카드
        val (statusCard, statusBox) = makeCard("마스터 상태")
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(10) }
            background = circle(col(R.color.danger))
        }
        statusRow.addView(statusDot)
        statusTitle = tv("OFF", 22f, col(R.color.danger), true)
        statusRow.addView(statusTitle)
        statusBox.addView(statusRow)
        statusSub = tv("", 12.5f).apply { setPadding(0, dp(4), 0, 0) }
        statusBox.addView(statusSub)
        modeStatus = tv(
            "대기 중 (팝업 감지 시 ON)",
            14f,
            col(R.color.text_secondary),
            true
        ).apply { setPadding(0, dp(8), 0, 0) }
        statusBox.addView(modeStatus)
        root.addView(statusCard)

        // ---- 상시 듣기 ON/OFF (맨 위 눈에 띄는 카드)
        val (contCard, contBox) = makeCard("상시 듣기 모드")
        contCard.strokeColor = col(R.color.primary)
        contCard.strokeWidth = dp(2)
        swContinuous = MaterialSwitch(this).apply {
            text = "상시 듣기 (항상 마이크 ON)"
            setTextColor(col(R.color.text_primary))
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(6), 0, dp(2))
        }
        contBox.addView(
            swContinuous,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        contBox.addView(
            tv(
                "켜면 콜 팝업이 없어도 계속 듣고 말한 버튼을 찾아 클릭해요. (배터리·오인식 주의)",
                12.5f
            ).apply { setPadding(0, 0, 0, dp(4)) }
        )

        // ---- 실시간 마이크 진단 스트립 (스위치 바로 아래)
        val diagBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(col(R.color.surface_variant))
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        diagBox.addView(tv("실시간 마이크 진단 — 말하면 여기를 보세요", 12f, col(R.color.text_secondary), true))
        val diagStateRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        diagState = tv("대기", 15f, col(R.color.text_secondary), true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        diagRmsValue = tv("- dB", 12f, col(R.color.text_secondary))
        diagStateRow.addView(diagState)
        diagStateRow.addView(diagRmsValue)
        diagBox.addView(diagStateRow)
        diagRmsBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(col(R.color.accent))
            progressBackgroundTintList = ColorStateList.valueOf(col(R.color.surface))
        }
        diagBox.addView(
            diagRmsBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(10)
            ).apply { topMargin = dp(2); bottomMargin = dp(2) }
        )
        diagHeard = tv("마지막 들린 말: —", 12.5f, col(R.color.text_primary)).apply {
            setPadding(0, dp(2), 0, 0)
        }
        diagBox.addView(diagHeard)
        diagAvailable = tv("인식기: 확인 전 · 알림 서비스: OFF", 11f, col(R.color.text_secondary)).apply {
            setPadding(0, dp(2), 0, 0)
        }
        diagBox.addView(diagAvailable)
        contBox.addView(
            diagBox,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        )

        swContinuous.setOnCheckedChangeListener { _, checked ->
            if (suppressContinuousCallback) return@setOnCheckedChangeListener
            Prefs.setContinuousListen(this, checked)
            if (checked && Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1003)
            }
            applyContinuousToService()
            renderStatus()
        }
        root.addView(contCard)

        // ---- 권한 체크리스트
        val (permCard, permBox) = makeCard("권한 체크리스트")

        val r1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        rowAccess = tv("", 13f).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        btnAccess = btn("켜기") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        r1.addView(rowAccess)
        r1.addView(btnAccess)
        permBox.addView(r1)

        val r2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        rowMic = tv("", 13f).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        btnMic = btn("허용") {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1001)
        }
        r2.addView(rowMic)
        r2.addView(btnMic)
        permBox.addView(r2)

        val r3 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        rowBt = tv("", 13f).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        btnBt = btn("허용") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1002)
            } else {
                toast("Android 11 이하에서는 자동 허용됩니다")
            }
        }
        r3.addView(rowBt)
        r3.addView(btnBt)
        permBox.addView(r3)
        root.addView(permCard)

        // ---- 테스트
        val (testCard, testBox) = makeCard("테스트 (실제 콜 없이 바로 확인)")
        addButton(testBox, btn("테스트 콜 팝업 띄우기") { showTestCallDialog() })
        addButton(
            testBox,
            btn(
                "쿠팡풍 '밀어서 수락' 슬라이드 테스트",
                com.google.android.material.R.attr.materialButtonOutlinedStyle
            ) { showSlideTestDialog() }
        )
        addButton(
            testBox,
            btn("수동으로 한 번 듣기") { manualListen() }
        )
        testBox.addView(
            tv("팝업/바가 뜨면 마이크가 켜집니다. \"수락\", \"거절\", \"밀어 수락\", \"닫기\" 라고 말해 보세요. 상시 듣기를 켜면 팝업 없이도 계속 들어요.", 12f)
                .apply { setPadding(0, dp(2), 0, 0) }
        )
        root.addView(testCard)

        // ---- 설정
        val (setCard, setBox) = makeCard("설정 (트리거 · 별칭 · 듣기)")
        etTriggers = addTextField(
            setBox,
            "트리거 문구 (쉼표로 구분)",
            Prefs.DEFAULT_TRIGGERS,
            singleLine = false
        )
        etAccept = addTextField(
            setBox,
            "수락 별칭 (쉼표로 구분 · 예: 수락, 잡아, 받아, 오케이)",
            Prefs.DEFAULT_ACCEPT
        )
        etReject = addTextField(
            setBox,
            "거절 별칭 (쉼표로 구분 · 예: 거절, 패스, 넘겨)",
            Prefs.DEFAULT_REJECT
        )

        val listenRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(10))
        }
        listenRow.addView(
            tv("듣기 시간", 13f, col(R.color.text_primary)).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        spListen = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listenOptions.map { "${it}초" }
            )
        }
        listenRow.addView(spListen)
        setBox.addView(listenRow)

        swSound = addSwitch(setBox, "소리 큐 (삐-) — 마이크 켜짐 알림")
        swVibrate = addSwitch(setBox, "진동 큐 — 마이크 켜짐 알림")
        swAlias = addSwitch(setBox, "별칭 매칭 — 패스→거절, 잡아/받아/오케이→수락")

        val saveRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        saveRow.addView(
            btn("설정 저장") { saveSettings() }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginEnd = dp(8) }
            }
        )
        saveRow.addView(
            btn("기본값 복원", com.google.android.material.R.attr.materialButtonOutlinedStyle) {
                resetSettings()
            }
        )
        setBox.addView(saveRow)
        root.addView(setCard)

        // ---- 최근 실행 기록
        val (logCard, logBox) = makeCard("최근 실행 기록")
        val logHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        logHeader.addView(
            tv("들린 말 → 찾은 버튼 → 클릭/슬라이드 결과", 12f).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        logHeader.addView(
            btn("지우기", com.google.android.material.R.attr.materialButtonOutlinedStyle) {
                LogStore.clear(this@MainActivity)
            }.apply {
                textSize = 12f
            }
        )
        logBox.addView(logHeader)
        logsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        logBox.addView(logsContainer)
        root.addView(logCard)

        return scroll
    }

    private fun addTextField(
        parent: LinearLayout,
        hint: String,
        initial: String,
        singleLine: Boolean = true
    ): TextInputEditText {
        val til = TextInputLayout(this).apply {
            this.hint = hint
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            setBoxStrokeColorStateList(ColorStateList.valueOf(col(R.color.primary)))
            setHintTextColor(ColorStateList.valueOf(col(R.color.text_secondary)))
        }
        val et = TextInputEditText(this).apply {
            setText(initial)
            setTextColor(col(R.color.text_primary))
            textSize = 13f
            if (singleLine) {
                isSingleLine = true
                maxLines = 1
            } else {
                isSingleLine = false
                maxLines = 3
            }
        }
        til.addView(
            et,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        parent.addView(
            til,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        )
        return et
    }

    private fun addSwitch(parent: LinearLayout, label: String): MaterialSwitch {
        val sw = MaterialSwitch(this).apply {
            text = label
            setTextColor(col(R.color.text_primary))
            textSize = 13f
            setPadding(0, dp(4), 0, dp(4))
        }
        parent.addView(
            sw,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        return sw
    }

    // ---------------------------------------------------------------- Status

    private fun isAccessibilityEnabled(): Boolean {
        try {
            val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            val list = am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            if (list != null) {
                for (info in list) {
                    val si = info.resolveInfo?.serviceInfo ?: continue
                    if (si.packageName == packageName &&
                        si.name.endsWith("VoiceTouchAccessibilityService")
                    ) return true
                }
            }
        } catch (_: Throwable) {
        }
        if (VoiceTouchAccessibilityService.instance != null) return true

        return try {
            val component = ComponentName(this, VoiceTouchAccessibilityService::class.java)
            val flat = Settings.Secure.getString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(flat)
            val full = component.flattenToString()
            val short = component.flattenToShortString()
            for (item in splitter) {
                if (item.equals(full, true) || item.equals(short, true)) return true
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun renderStatus() {
        val access = isAccessibilityEnabled()
        val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val btNeeded = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val bt = !btNeeded ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        val on = access && mic && bt
        val contPref = Prefs.continuousListen(this)
        val contRunning = VoiceTouchAccessibilityService.instance?.isContinuousListening == true

        statusDot.background = circle(if (on) col(R.color.success) else col(R.color.danger))
        statusTitle.text = if (on) "ON" else "OFF"
        statusTitle.setTextColor(if (on) col(R.color.success) else col(R.color.danger))

        if (::swContinuous.isInitialized && swContinuous.isChecked != contPref) {
            suppressContinuousCallback = true
            swContinuous.isChecked = contPref
            suppressContinuousCallback = false
        }

        if (::modeStatus.isInitialized) {
            when {
                contRunning -> {
                    modeStatus.text = "상시 듣기 실행 중 🎤"
                    modeStatus.setTextColor(col(R.color.accent))
                }
                contPref -> {
                    modeStatus.text = "상시 듣기 ON — 접근성 서비스·마이크 권한을 허용하면 자동 시작"
                    modeStatus.setTextColor(col(R.color.warning))
                }
                else -> {
                    modeStatus.text = "대기 중 (팝업 감지 시 ON)"
                    modeStatus.setTextColor(col(R.color.text_secondary))
                }
            }
        }

        statusSub.text = when {
            !access -> "접근성 서비스를 켜야 화면을 읽고 클릭·슬라이드할 수 있어요"
            !mic -> "마이크 권한이 필요해요"
            !bt -> "블루투스 마이크 권한을 허용해 주세요 (헬멧 인터콤 마이크)"
            contRunning -> "상시 듣기 실행 중 — 콜 팝업이 없어도 계속 듣고 말한 버튼을 찾아 클릭합니다"
            else -> "준비됨 · 트리거 문구가 뜨면 ${Prefs.listenSeconds(this)}초 동안 자동으로 듣습니다"
        }

        if (access) {
            rowAccess.text = "✓ 접근성 서비스 켜짐"
            rowAccess.setTextColor(col(R.color.success))
            btnAccess.text = "설정"
        } else {
            rowAccess.text = "✗ 접근성 서비스 꺼짐"
            rowAccess.setTextColor(col(R.color.danger))
            btnAccess.text = "켜기"
        }

        if (mic) {
            rowMic.text = "✓ 마이크 권한 허용됨"
            rowMic.setTextColor(col(R.color.success))
            btnMic.visibility = View.GONE
        } else {
            rowMic.text = "✗ 마이크 권한 없음"
            rowMic.setTextColor(col(R.color.warning))
            btnMic.visibility = View.VISIBLE
        }

        if (btNeeded) {
            btnBt.visibility = View.VISIBLE
            if (bt) {
                rowBt.text = "✓ 블루투스 마이크 권한 허용됨"
                rowBt.setTextColor(col(R.color.success))
                btnBt.visibility = View.GONE
            } else {
                rowBt.text = "✗ 블루투스 마이크 권한 없음 (헬멧 인터콤용)"
                rowBt.setTextColor(col(R.color.warning))
            }
        } else {
            rowBt.text = "✓ 블루투스 마이크 — Android 11 이하 자동 허용"
            rowBt.setTextColor(col(R.color.success))
            btnBt.visibility = View.GONE
        }
        renderTelemetry()
    }

    // ------------------------------------------------------- Live telemetry

    private fun renderTelemetry() {
        if (!::diagState.isInitialized) return
        val kind = VoiceTelemetry.kind
        val active = VoiceTelemetry.listening || kind != VoiceTelemetry.KIND_IDLE
        val stateColor = when (kind) {
            VoiceTelemetry.KIND_READY -> col(R.color.accent)
            VoiceTelemetry.KIND_SPEECH -> col(R.color.success)
            VoiceTelemetry.KIND_ERROR -> col(R.color.danger)
            VoiceTelemetry.KIND_STARTING,
            VoiceTelemetry.KIND_PROCESSING -> col(R.color.warning)
            else -> col(R.color.text_secondary)
        }
        diagState.text = if (active) VoiceTelemetry.stateText else "대기"
        diagState.setTextColor(stateColor)

        val db = if (VoiceTelemetry.listening) VoiceTelemetry.rmsdB else 0f
        diagRmsBar.progress = ((db / 10f) * 100f).toInt().coerceIn(0, 100)
        diagRmsBar.progressTintList = ColorStateList.valueOf(
            when {
                !VoiceTelemetry.listening -> col(R.color.text_secondary)
                db >= 5f -> col(R.color.success)
                db >= 2f -> col(R.color.accent)
                else -> col(R.color.primary)
            }
        )
        diagRmsValue.text = if (VoiceTelemetry.listening) String.format(Locale.US, "%.1f dB", db) else "- dB"
        diagHeard.text = "마지막 들린 말: ${VoiceTelemetry.lastHeardRaw.ifBlank { "—" }}"
        val avail = when (VoiceTelemetry.recognitionAvailable) {
            true -> "사용 가능"
            false -> "없음(기기 음성인식 서비스 확인 필요)"
            null -> "확인 전"
        }
        diagAvailable.text = "인식기: $avail · ${VoiceTelemetry.fgsNote}"
    }

    // --------------------------------------------------------------- Settings

    private fun loadSettings() {
        val p = Prefs.get(this)
        etTriggers.setText(p.getString("triggers", Prefs.DEFAULT_TRIGGERS) ?: Prefs.DEFAULT_TRIGGERS)
        etAccept.setText(p.getString("accept_keywords", Prefs.DEFAULT_ACCEPT) ?: Prefs.DEFAULT_ACCEPT)
        etReject.setText(p.getString("reject_keywords", Prefs.DEFAULT_REJECT) ?: Prefs.DEFAULT_REJECT)
        val idx = listenOptions.indexOf(Prefs.listenSeconds(this))
        if (idx >= 0) spListen.setSelection(idx)
        swSound.isChecked = Prefs.cueSound(this)
        swVibrate.isChecked = Prefs.cueVibrate(this)
        swAlias.isChecked = Prefs.aliasEnabled(this)
        suppressContinuousCallback = true
        swContinuous.isChecked = Prefs.continuousListen(this)
        suppressContinuousCallback = false
    }

    private fun applyContinuousToService() {
        val svc = VoiceTouchAccessibilityService.instance
        if (svc != null) {
            svc.syncContinuousMode()
        } else if (Prefs.continuousListen(this)) {
            toast("접근성 서비스를 켜야 상시 듣기가 시작돼요")
        }
    }

    private fun saveSettings() {
        val triggers = etTriggers.text?.toString()?.trim().orEmpty().ifEmpty { Prefs.DEFAULT_TRIGGERS }
        val accept = etAccept.text?.toString()?.trim().orEmpty().ifEmpty { Prefs.DEFAULT_ACCEPT }
        val reject = etReject.text?.toString()?.trim().orEmpty().ifEmpty { Prefs.DEFAULT_REJECT }
        val sec = listenOptions[spListen.selectedItemPosition.coerceIn(0, listenOptions.lastIndex)]
        Prefs.get(this).edit()
            .putString("triggers", triggers)
            .putString("accept_keywords", accept)
            .putString("reject_keywords", reject)
            .putInt("listen_seconds", sec)
            .putBoolean("cue_sound", swSound.isChecked)
            .putBoolean("cue_vibrate", swVibrate.isChecked)
            .putBoolean("alias_enabled", swAlias.isChecked)
            .apply()
        toast("설정 저장됨")
        renderStatus()
    }

    private fun resetSettings() {
        Prefs.get(this).edit()
            .putString("triggers", Prefs.DEFAULT_TRIGGERS)
            .putString("accept_keywords", Prefs.DEFAULT_ACCEPT)
            .putString("reject_keywords", Prefs.DEFAULT_REJECT)
            .putInt("listen_seconds", Prefs.DEFAULT_LISTEN_SECONDS)
            .putBoolean("cue_sound", true)
            .putBoolean("cue_vibrate", true)
            .putBoolean("alias_enabled", true)
            .putBoolean("continuous_listen", Prefs.DEFAULT_CONTINUOUS_LISTEN)
            .apply()
        loadSettings()
        applyContinuousToService()
        toast("기본값으로 복원됨")
        renderStatus()
    }

    // ------------------------------------------------------------------ Tests

    private fun showTestCallDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle("배달을 수락하세요")
            .setMessage("4,800원 · 1.2km\n\n(테스트 콜 팝업 — 마이크가 켜지면 \"수락\" 또는 \"거절\" 이라고 말해 보세요)")
            .setNegativeButton("거절") { _, _ -> toast("거절 버튼 클릭됨 (테스트)") }
            .setPositiveButton("수락") { _, _ -> toast("수락 버튼 클릭됨 (테스트)") }
            .setNeutralButton("닫기", null)
            .show()
        if (!isAccessibilityEnabled()) {
            toast("접근성 서비스를 켜야 자동 듣기·클릭이 동작해요")
        }
    }

    private fun showSlideTestDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        container.addView(
            tv(
                "쿠팡풍 슬라이드 바 — 마이크가 켜지면 \"수락\", \"밀어 수락\", \"밀어서 수락\" 이라고 말해 보세요. (바를 직접 드래그해도 됩니다)",
                12f
            ).apply { setPadding(0, 0, 0, dp(14)) }
        )

        val barHeight = dp(60)
        val bar = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1F2E4D"))
                cornerRadius = (barHeight / 2).toFloat()
                setStroke(dp(1), Color.parseColor("#3B5B8F"))
            }
        }

        val knobSize = dp(48)
        val knob = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(col(R.color.primary))
            }
            layoutParams = FrameLayout.LayoutParams(knobSize, knobSize, Gravity.START or Gravity.CENTER_VERTICAL)
                .apply { leftMargin = dp(6) }
        }
        bar.addView(knob)

        val label = tv("밀어서 수락", 16f, Color.WHITE, true).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        bar.addView(label)

        var dlg: AlertDialog? = null
        var completed = false
        fun completeSlide() {
            if (completed) return
            completed = true
            toast("밀어서 수락 완료! ✨ (테스트)")
            dlg?.dismiss()
        }

        var startX = 0f
        var maxTravel = 1f
        bar.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = ev.rawX
                    maxTravel = (v.width - knobSize - dp(12)).coerceAtLeast(1).toFloat()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - startX).coerceIn(0f, maxTravel)
                    knob.translationX = dx
                    if (dx >= maxTravel * 0.7f) completeSlide()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
                else -> true
            }
        }

        container.addView(
            bar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                barHeight
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(8)
            }
        )

        dlg = MaterialAlertDialogBuilder(this)
            .setTitle("쿠팡풍 '밀어서 수락' 테스트")
            .setView(container)
            .setNegativeButton("닫기", null)
            .create()
        dlg.show()

        if (isAccessibilityEnabled()) {
            bar.postDelayed({
                if (!completed) {
                    VoiceTouchAccessibilityService.instance?.startManualListening()
                }
            }, 450L)
        } else {
            toast("접근성 서비스를 켜야 자동 듣기·슬라이드가 동작해요")
        }
    }

    private fun manualListen() {
        val svc = VoiceTouchAccessibilityService.instance
        if (svc == null) {
            toast("접근성 서비스를 먼저 켜 주세요 (권한 체크리스트 → 접근성 서비스 켜기)")
            return
        }
        svc.startManualListening()
    }

    // ------------------------------------------------------------------- Logs

    private fun renderLogs() {
        if (!::logsContainer.isInitialized) return
        logsContainer.removeAllViews()
        val logs = LogStore.load(this)
        if (logs.isEmpty()) {
            logsContainer.addView(
                tv("아직 기록이 없습니다. 테스트 콜 팝업이나 밀어서 수락 바를 띄우고 말해 보세요.", 12f)
                    .apply { setPadding(0, dp(8), 0, 0) }
            )
            return
        }
        for (e in logs.take(15)) {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(col(R.color.surface_variant))
                    cornerRadius = dp(10).toFloat()
                }
                setPadding(dp(10), dp(8), dp(10), dp(8))
            }
            box.addView(
                TextView(this).apply {
                    text = "${LogStore.formatTime(e.time)}  ${if (e.success) "✅" else "❌"}  ${e.action}"
                    setTextColor(if (e.success) col(R.color.success) else col(R.color.warning))
                    textSize = 13f
                    setTypeface(typeface, Typeface.BOLD)
                }
            )
            box.addView(
                tv(
                    "들린 말: ${e.heard.ifBlank { "-" }} → 찾은 버튼: ${e.matchedText}",
                    12.5f,
                    col(R.color.text_primary)
                ).apply { setPadding(0, dp(3), 0, 0) }
            )
            box.addView(
                tv("패키지: ${e.packageName.ifBlank { "-" }} · ${e.method} · ${e.bounds}", 11f)
                    .apply { setPadding(0, dp(2), 0, 0) }
            )
            val extra = buildString {
                append("트리거: ${e.trigger}")
                if (e.note.isNotBlank()) append(" · ${e.note}")
            }
            box.addView(tv(extra, 11f).apply { setPadding(0, dp(1), 0, 0) })
            logsContainer.addView(
                box,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            )
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
