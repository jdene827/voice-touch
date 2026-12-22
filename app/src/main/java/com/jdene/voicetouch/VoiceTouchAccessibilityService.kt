package com.jdene.voicetouch

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast

/**
 * Voice Touch 핵심 엔진.
 *
 * 1. 화면(모든 패키지)의 접근성 노드 글자를 감시하다가 트리거 문구가 보이면 자동으로 마이크를 켠다.
 * 2. 인식된 말(부분 결과 포함)을 화면의 글자/설명과 동적으로 매칭해 가장 버튼다운 노드를 찾는다.
 * 3. 매칭 노드(또는 부모 행)에 "밀어서/슬라이드/밀기"가 있거나 "밀어 수락"처럼 말한 경우
 *    왼쪽→오른쪽 스와이프(dispatchGesture, 420ms)를 실행한다.
 * 4. 그 외에는 performAction(ACTION_CLICK) → 실패 시 제스처 탭으로 클릭한다.
 * 5. 모든 시도(패키지·버튼 글자·좌표·방법·성공 여부)를 실행 로그에 남긴다.
 */
class VoiceTouchAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: VoiceTouchAccessibilityService? = null

        const val ACTION_STATE_CHANGED = "com.jdene.voicetouch.STATE_CHANGED"

        private const val TAG = "VoiceTouch"
        private const val MAX_NODES = 600
        private const val SWIPE_DURATION_MS = 420L
        private const val CONTINUOUS_TRIGGER = "상시 듣기"

        /** 매칭 실행 직후 같은 말이 연속으로 두 번 실행되지 않도록 하는 디바운스 */
        private const val MATCH_DEBOUNCE_MS = 1500L
    }

    private val main = Handler(Looper.getMainLooper())
    private var listener: VoiceListenerManager? = null
    private var lastTriggerAt = 0L
    private var lastMatchAt = 0L
    private var triggerLatched = false
    private var lastScanAt = 0L

    /** 상시 듣기 모드가 실제로 실행 중인지 */
    val isContinuousListening: Boolean
        get() = listener?.isContinuous == true

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        listener = VoiceListenerManager(this)
        syncContinuousMode()
        notifyStateChanged()
        Log.d(TAG, "Accessibility service connected")
    }

    override fun onDestroy() {
        instance = null
        listener?.release()
        listener = null
        notifyStateChanged()
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val l = listener ?: return
        // 상시 듣기 실행 중이거나 이미 듣는 중이면 트리거 스캔을 건너뛴다
        if (l.isContinuous || l.isListening) return

        val now = System.currentTimeMillis()
        if (now - lastScanAt < 120L) return
        lastScanAt = now

        val nodes = scanNodes()
        val trigger = findTrigger(nodes)
        if (trigger != null) {
            val cooldownMs = Prefs.cooldownSeconds(this) * 1000L
            if (!triggerLatched && now - lastTriggerAt >= cooldownMs) {
                triggerLatched = true
                lastTriggerAt = now
                startListening(trigger, manual = false)
            }
        } else {
            // 팝업이 사라지면 래치 해제 → 다음 팝업에서 다시 트리거
            triggerLatched = false
        }
    }

    /** SharedPreferences 의 상시 듣기 설정과 접근성·마이크 권한 상태를 맞춰 실행/중지한다. */
    fun syncContinuousMode() {
        val l = listener ?: return
        val micGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val want = Prefs.continuousListen(this) && micGranted
        if (want) {
            if (!l.isContinuous) startContinuousListening()
        } else if (l.isContinuous) {
            l.stopContinuous()
            Log.d(TAG, "Continuous listen stopped")
            notifyStateChanged()
        }
    }

    private fun startContinuousListening() {
        val l = listener ?: return
        l.startContinuous(object : VoiceListenerManager.Callback {
            override fun onHeard(text: String, isFinal: Boolean, candidates: List<String>) {
                handleHeard(CONTINUOUS_TRIGGER, text, candidates)
            }

            override fun onFinished(reason: String, lastHeard: String) {
                // 상시 듣기 세션의 자동 재시작은 로그를 남기지 않는다.
                // 권한 상실 등으로 상시 듣기 자체가 멈춘 경우에만 상태를 갱신한다.
                if (listener?.isContinuous != true) notifyStateChanged()
            }
        })
        Log.d(TAG, "Continuous listen started")
        notifyStateChanged()
    }

    private fun notifyStateChanged() {
        try {
            sendBroadcast(Intent(ACTION_STATE_CHANGED).setPackage(packageName))
        } catch (_: Throwable) {
        }
    }

    /** 메인 화면의 "수동으로 한 번 듣기" 버튼에서 호출 */
    fun startManualListening() {
        val l = listener
        if (l == null) {
            Toast.makeText(this, "접근성 서비스가 아직 연결되지 않았어요", Toast.LENGTH_SHORT).show()
            return
        }
        if (l.isContinuous) {
            Toast.makeText(this, "상시 듣기 실행 중이에요 — 계속 듣고 있어요", Toast.LENGTH_SHORT).show()
            return
        }
        if (l.isListening) {
            Toast.makeText(this, "이미 듣고 있어요", Toast.LENGTH_SHORT).show()
            return
        }
        startListening("수동 듣기", manual = true)
    }

    private fun startListening(trigger: String, manual: Boolean) {
        val l = listener ?: return
        if (manual) {
            Toast.makeText(this, "듣는 중… 말해 주세요", Toast.LENGTH_SHORT).show()
        }
        l.start(trigger, object : VoiceListenerManager.Callback {
            override fun onHeard(text: String, isFinal: Boolean, candidates: List<String>) {
                handleHeard(trigger, text, candidates)
            }

            override fun onFinished(reason: String, lastHeard: String) {
                addLog(
                    pkg = currentPackageName(),
                    trigger = trigger,
                    heard = lastHeard,
                    matched = "-",
                    action = "없음",
                    method = "-",
                    bounds = "-",
                    success = false,
                    note = reason
                )
            }
        })
    }

    private fun handleHeard(trigger: String, heard: String, candidates: List<String> = listOf(heard)) {
        val l = listener ?: return
        if (!l.isListening) return
        // 매칭 실행 후 1.5초 디바운스 — 같은 말이 연속으로 두 번 실행되지 않게
        val now = System.currentTimeMillis()
        if (now - lastMatchAt < MATCH_DEBOUNCE_MS) return
        val nodes = scanNodes()
        // 1순위 후보뿐 아니라 인식 후보 최대 5개를 모두 화면 글자와 대조한다
        val candList = (candidates + heard)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { TextMatch.normalize(it) }
        var plan: MatchPlan? = null
        var matchedHeard = heard
        for (c in candList) {
            val p = resolveMatch(c, nodes)
            if (p != null) {
                plan = p
                matchedHeard = c
                break
            }
        }
        val matched = plan ?: return
        lastMatchAt = now
        // 매칭 즉시 마이크·SCO 해제
        // (상시 듣기 모드에서는 현재 세션만 끝내고 400ms 뒤 자동 재시작)
        l.stopNow()
        executePlan(trigger, matchedHeard, matched)
    }

    private fun resolveMatch(heardRaw: String, nodes: List<ScreenNode>): MatchPlan? {
        val heard = heardRaw.trim()
        if (heard.isEmpty()) return null

        // 1) "밀어/슬라이드" 강제 슬라이드 접두어
        var forceSwipe = false
        var qRaw = heard
        val prefixes = listOf("밀어서 ", "밀어 ", "슬라이드로 ", "슬라이드 ", "밀기 ")
        for (p in prefixes) {
            if (qRaw.startsWith(p)) {
                forceSwipe = true
                qRaw = qRaw.removePrefix(p).trim()
                break
            }
        }
        if (!forceSwipe && (qRaw == "밀어" || qRaw == "밀어서" || qRaw == "슬라이드" || qRaw == "밀기")) {
            forceSwipe = true
            qRaw = ""
        }

        val heardNorm = TextMatch.normalize(heard)

        // 띄어쓰기 없이 인식된 경우("밀어수락", "슬라이드수락")도 강제 슬라이드로 처리
        if (!forceSwipe) {
            val stripNorms = listOf("밀어서", "슬라이드로", "슬라이드", "밀어", "밀기")
            for (sp in stripNorms) {
                if (heardNorm == sp) {
                    forceSwipe = true
                    qRaw = ""
                    break
                }
                if (heardNorm.startsWith(sp) && heardNorm.length > sp.length) {
                    forceSwipe = true
                    qRaw = heardNorm.removePrefix(sp)
                    break
                }
            }
        }

        val qNorm = TextMatch.normalize(qRaw)
        val candidateQueries = ArrayList<String>()
        if (qNorm.isNotEmpty()) candidateQueries.add(qRaw)

        // "네 수락", "수락할게"처럼 발화 안에 설정된 키워드가 들어 있으면 그 키워드로도 시도
        val allKeywords = Prefs.acceptKeywords(this) + Prefs.rejectKeywords(this)
        for (kw in allKeywords) {
            val k = TextMatch.normalize(kw)
            if (k.length >= 2 && heardNorm.contains(k) &&
                candidateQueries.none { TextMatch.normalize(it) == k }
            ) {
                candidateQueries.add(kw)
            }
        }

        // "밀어"만 말했고 대상 단어가 없으면 슬라이드 바 문구로 찾기
        if (forceSwipe && candidateQueries.isEmpty()) {
            candidateQueries.addAll(listOf("밀어서", "슬라이드", "밀기"))
        }

        // 2) 동적 화면 글자 매칭 (1차)
        for (q in candidateQueries) {
            val m = ScreenMatcher.bestMatch(q, nodes)
            if (m != null) {
                return MatchPlan(m, forceSwipe, aliasUsed = false)
            }
        }

        // 3) 별칭 폴백 (패스→거절, 잡아/받아/오케이→수락 등)
        if (Prefs.aliasEnabled(this)) {
            val acceptKw = Prefs.acceptKeywords(this).map { TextMatch.normalize(it) }.filter { it.isNotEmpty() }
            val rejectKw = Prefs.rejectKeywords(this).map { TextMatch.normalize(it) }.filter { it.isNotEmpty() }
            val isAccept = acceptKw.any { TextMatch.matchesKeyword(heardNorm, it) }
            val isReject = rejectKw.any { TextMatch.matchesKeyword(heardNorm, it) }
            val aliasTargets: List<String> = when {
                isAccept -> listOf("수락", "배달받기", "확인")
                isReject -> listOf("거절", "닫기", "건너뛰기")
                else -> emptyList()
            }
            for (target in aliasTargets) {
                val m = ScreenMatcher.bestMatch(target, nodes)
                if (m != null) {
                    return MatchPlan(m, forceSwipe, aliasUsed = true)
                }
            }
        }
        return null
    }

    private fun executePlan(trigger: String, heard: String, plan: MatchPlan) {
        val item = plan.match.item
        val pkg = item.packageName.ifEmpty { currentPackageName() }
        val slideByText = rowHasSlideText(item.node)
        val needSlide = plan.forceSwipe || slideByText

        if (needSlide) {
            val bar = findSlideBounds(item.node)
            val baseNote = when {
                plan.forceSwipe -> "음성 강제 슬라이드"
                else -> "밀어서/슬라이드 텍스트 감지"
            }
            val note = if (plan.aliasUsed) "$baseNote · 별칭 매칭" else baseNote
            swipeLeftToRight(bar) { ok ->
                addLog(
                    pkg = pkg,
                    trigger = trigger,
                    heard = heard,
                    matched = item.text,
                    action = "슬라이드 (L→R)",
                    method = "dispatchGesture",
                    bounds = fmtRect(bar),
                    success = ok,
                    note = note
                )
            }
            return
        }

        val target = item.clickableTarget
        var nodeClicked = false
        if (target != null) {
            nodeClicked = try {
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (_: Throwable) {
                false
            }
        }
        if (nodeClicked && target != null) {
            addLog(
                pkg = pkg,
                trigger = trigger,
                heard = heard,
                matched = item.text,
                action = "클릭",
                method = "ACTION_CLICK",
                bounds = fmtRect(rectOf(target)),
                success = true,
                note = if (plan.aliasUsed) "별칭 매칭" else ""
            )
        } else {
            val r = if (target != null) rectOf(target) else item.bounds
            tapCenter(r) { ok ->
                addLog(
                    pkg = pkg,
                    trigger = trigger,
                    heard = heard,
                    matched = item.text,
                    action = "클릭",
                    method = "제스처 탭",
                    bounds = fmtRect(r),
                    success = ok,
                    note = if (plan.aliasUsed) "별칭 매칭" else ""
                )
            }
        }
    }

    // ---------------------------------------------------------------- Node scan

    private fun collectRoots(): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        val seen = HashSet<Int>()
        try {
            val active = rootInActiveWindow
            if (active != null) {
                roots.add(active)
                seen.add(active.windowId)
            }
        } catch (_: Throwable) {
        }
        try {
            val wins = windows
            if (wins != null) {
                for (w in wins) {
                    if (w == null) continue
                    if (seen.contains(w.id)) continue
                    val r = w.root ?: continue
                    roots.add(r)
                    seen.add(w.id)
                }
            }
        } catch (_: Throwable) {
        }
        return roots
    }

    private fun scanNodes(): List<ScreenNode> {
        val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(1)
        val temp = ArrayList<ScreenNode>()
        for (root in collectRoots()) {
            collectVisible(root, temp, screenH, 0)
        }
        val dedup = LinkedHashMap<String, ScreenNode>()
        for (n in temp) {
            val key = "${n.packageName}|${n.text}|${n.bounds.toShortString()}|${n.node.windowId}"
            if (!dedup.containsKey(key)) dedup[key] = n
        }
        return dedup.values.toList()
    }

    private fun collectVisible(
        node: AccessibilityNodeInfo,
        out: MutableList<ScreenNode>,
        screenH: Int,
        depth: Int
    ) {
        if (out.size >= MAX_NODES || depth > 50) return
        try {
            val primary = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val rect = rectOf(node)
            if (node.isVisibleToUser && !rect.isEmpty && (primary.isNotEmpty() || desc.isNotEmpty())) {
                val target = ScreenMatcher.findClickableTarget(node)
                val cls = node.className?.toString() ?: ""
                val isButton = cls.contains("Button", ignoreCase = true)
                val pkg = node.packageName?.toString() ?: ""
                val bottomRatio = (rect.centerY().toFloat() / screenH.toFloat()).coerceIn(0f, 1f)
                if (primary.isNotEmpty()) {
                    out.add(
                        ScreenNode(
                            node = node, text = primary, bounds = rect,
                            clickableLike = target != null, isButtonClass = isButton,
                            packageName = pkg, clickableTarget = target, bottomRatio = bottomRatio
                        )
                    )
                }
                if (desc.isNotEmpty() && desc != primary) {
                    out.add(
                        ScreenNode(
                            node = node, text = desc, bounds = rect,
                            clickableLike = target != null, isButtonClass = isButton,
                            packageName = pkg, clickableTarget = target, bottomRatio = bottomRatio
                        )
                    )
                }
            }
            val count = node.childCount
            for (i in 0 until count) {
                if (out.size >= MAX_NODES) return
                val child = try {
                    node.getChild(i)
                } catch (_: Throwable) {
                    null
                } ?: continue
                collectVisible(child, out, screenH, depth + 1)
            }
        } catch (_: Throwable) {
        }
    }

    private fun findTrigger(nodes: List<ScreenNode>): String? {
        val triggers = Prefs.triggers(this)
        for (phrase in triggers) {
            val np = TextMatch.normalize(phrase)
            if (np.isEmpty()) continue
            for (n in nodes) {
                if (TextMatch.normalize(n.text).contains(np)) return phrase
            }
        }
        return null
    }

    // ------------------------------------------------------------- Slide / Click

    private fun rowHasSlideText(node: AccessibilityNodeInfo): Boolean {
        val keys = listOf("밀어서", "슬라이드", "밀기")
        fun hasKey(s: CharSequence?): Boolean {
            val t = s?.toString() ?: return false
            return keys.any { t.contains(it) }
        }
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth <= 4) {
            val c0 = cur
            try {
                if (hasKey(c0.text) || hasKey(c0.contentDescription)) return true
                if (depth <= 2) {
                    val parent = c0.parent
                    if (parent != null) {
                        val n = parent.childCount
                        for (i in 0 until minOf(n, 30)) {
                            val child = try {
                                parent.getChild(i)
                            } catch (_: Throwable) {
                                null
                            } ?: continue
                            if (hasKey(child.text) || hasKey(child.contentDescription)) return true
                        }
                    }
                }
                cur = c0.parent
            } catch (_: Throwable) {
                break
            }
            depth++
        }
        return false
    }

    private fun findSlideBounds(node: AccessibilityNodeInfo): Rect {
        val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(1)
        var best = rectOf(node)
        if (best.width() >= screenW * 0.45f) return best

        var widest = best
        var cur: AccessibilityNodeInfo? = try {
            node.parent
        } catch (_: Throwable) {
            null
        }
        var depth = 0
        while (cur != null && depth <= 6) {
            val c = cur
            val r = rectOf(c)
            if (r.width() > widest.width()) widest = r
            if (r.width() >= screenW * 0.45f && !r.isEmpty) return r
            cur = try {
                c.parent
            } catch (_: Throwable) {
                null
            }
            depth++
        }
        return widest
    }

    private fun tapCenter(r: Rect, onDone: (Boolean) -> Unit) {
        val dm = resources.displayMetrics
        val maxX = dm.widthPixels.coerceAtLeast(1) - 1
        val maxY = dm.heightPixels.coerceAtLeast(1) - 1
        val cx = r.centerX().coerceIn(0, maxX).toFloat()
        val cy = r.centerY().coerceIn(0, maxY).toFloat()
        val path = Path().apply {
            moveTo(cx, cy)
            lineTo(cx + 1f, cy)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchWithCallback(gesture, onDone)
    }

    private fun swipeLeftToRight(bounds: Rect, onDone: (Boolean) -> Unit) {
        val dm = resources.displayMetrics
        val maxX = dm.widthPixels.coerceAtLeast(1) - 1
        val maxY = dm.heightPixels.coerceAtLeast(1) - 1
        val w = bounds.width()
        val h = bounds.height()
        if (w <= 0 || h <= 0) {
            onDone(false)
            return
        }
        val startX = (bounds.left + w * 0.12f).coerceIn(0f, maxX.toFloat())
        val endX = (bounds.right - w * 0.10f).coerceIn(0f, maxX.toFloat())
        val y = bounds.centerY().coerceIn(0, maxY).toFloat()
        if (endX <= startX) {
            onDone(false)
            return
        }
        val path = Path().apply {
            moveTo(startX, y)
            lineTo(endX, y)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, SWIPE_DURATION_MS)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchWithCallback(gesture, onDone)
    }

    private fun dispatchWithCallback(gesture: GestureDescription, onDone: (Boolean) -> Unit) {
        try {
            val ok = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    onDone(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    onDone(false)
                }
            }, null)
            if (!ok) onDone(false)
        } catch (t: Throwable) {
            Log.w(TAG, "dispatchGesture failed: ${t.message}")
            onDone(false)
        }
    }

    // ------------------------------------------------------------------- Utils

    private fun rectOf(node: AccessibilityNodeInfo): Rect {
        val r = Rect()
        try {
            node.getBoundsInScreen(r)
        } catch (_: Throwable) {
        }
        return r
    }

    private fun fmtRect(r: Rect): String = "[${r.left},${r.top}][${r.right},${r.bottom}]"

    private fun currentPackageName(): String {
        return try {
            rootInActiveWindow?.packageName?.toString() ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    private fun addLog(
        pkg: String,
        trigger: String,
        heard: String,
        matched: String,
        action: String,
        method: String,
        bounds: String,
        success: Boolean,
        note: String
    ) {
        LogStore.add(
            this,
            LogEntry(
                time = System.currentTimeMillis(),
                packageName = pkg,
                trigger = trigger,
                heard = heard.ifBlank { "(들린 말 없음)" },
                matchedText = matched,
                action = action,
                method = method,
                bounds = bounds,
                success = success,
                note = note
            )
        )
        Log.d(TAG, "LOG pkg=$pkg trigger=$trigger heard=$heard matched=$matched action=$action method=$method bounds=$bounds success=$success $note")
        val msg = if (success) "$action 성공: $matched" else "$action 실패: $matched"
        main.post {
            try {
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) {
            }
        }
    }
}
