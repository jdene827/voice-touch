package com.jdene.voicetouch

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

data class ScreenNode(
    val node: AccessibilityNodeInfo,
    val text: String,
    val bounds: Rect,
    val clickableLike: Boolean,
    val isButtonClass: Boolean,
    val packageName: String,
    val clickableTarget: AccessibilityNodeInfo?,
    val bottomRatio: Float
)

data class NodeMatch(
    val item: ScreenNode,
    val score: Double,
    val queryNorm: String
)

data class MatchPlan(
    val match: NodeMatch,
    val forceSwipe: Boolean,
    val aliasUsed: Boolean
)

object ScreenMatcher {

    /** 자신 또는 최대 6단계 상위 부모 중 클릭 가능한 노드 찾기 */
    fun findClickableTarget(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth <= 6) {
            val c = cur
            try {
                if (c.isVisibleToUser) {
                    if (c.isClickable && c.isEnabled) return c
                    val cls = c.className?.toString() ?: ""
                    if (cls.contains("Button", ignoreCase = true) && c.isEnabled) return c
                    if (c.isEnabled) {
                        val actions = c.actionList
                        for (a in actions) {
                            if (a.id == AccessibilityNodeInfo.ACTION_CLICK) return c
                        }
                    }
                }
            } catch (_: Throwable) {
            }
            cur = try {
                c.parent
            } catch (_: Throwable) {
                null
            }
            depth++
        }
        return null
    }

    /**
     * 말한 단어(queryRaw)를 화면 노드 글자에서 점수 순으로 찾는다.
     * 1) 클릭 가능/버튼 노드의 정확 일치 (최고점)
     * 2) 아무 노드의 정확 일치
     * 3) 짧은 노드(<=10자) 안에 포함 (클릭 가능/버튼 우대)
     * 4) 긴 노드 안에 포함 (짧은 글자·아래쪽(액션 영역) 우대, 안내문구 헤더 제외)
     */
    fun bestMatch(queryRaw: String, nodes: List<ScreenNode>): NodeMatch? {
        val q = TextMatch.normalize(queryRaw)
        if (q.isEmpty()) return null
        var best: NodeMatch? = null
        for (n in nodes) {
            val raw = n.text
            if (raw.isBlank()) continue
            val nt = TextMatch.normalize(raw)
            if (nt.isEmpty()) continue
            val rawLen = raw.trim().length
            val click = n.clickableLike
            val button = n.isButtonClass
            var score = Double.NEGATIVE_INFINITY

            if (nt == q) {
                score = 1000.0 +
                    (if (click) 120.0 else 0.0) +
                    (if (button) 40.0 else 0.0) +
                    n.bottomRatio * 20.0
            } else if (q.length >= 2 && nt.contains(q)) {
                if (TextMatch.isInstructional(raw)) continue
                if (rawLen <= 10) {
                    // 짧은 버튼/라벨
                    score = 500.0 +
                        (if (click) 100.0 else 0.0) +
                        (if (button) 30.0 else 0.0) -
                        rawLen * 1.0 +
                        n.bottomRatio * 30.0
                } else {
                    // 긴 텍스트 안에 포함: 짧을수록, 아래쪽(액션 영역)일수록 우대
                    score = 200.0 +
                        (if (click) 50.0 else 0.0) -
                        minOf(nt.length, 80) * 2.0 +
                        n.bottomRatio * 40.0
                }
            }

            if (score == Double.NEGATIVE_INFINITY) continue
            val m = NodeMatch(n, score, q)
            if (best == null || m.score > best.score) best = m
        }
        return best
    }
}
