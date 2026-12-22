package com.jdene.voicetouch

object TextMatch {
    /** 공백·문장부호를 제거하고 소문자로 정규화 (한글/영문/숫자만 남김) */
    fun normalize(s: String): String {
        val sb = StringBuilder()
        for (ch in s.lowercase()) {
            if (ch.isLetterOrDigit()) sb.append(ch)
        }
        return sb.toString()
    }

    /** "배달을 수락하세요" 같은 안내 문구(헤더) 판별 */
    fun isInstructional(s: String): Boolean {
        val t = s.trim()
        return t.endsWith("하세요") || t.endsWith("해주세요") || t.endsWith("하십시오") ||
            t.endsWith("하시오") || t.endsWith("바랍니다") || t.endsWith("해주세여") ||
            t.endsWith("하기")
    }

    fun matchesKeyword(heardNorm: String, keywordNorm: String): Boolean {
        if (keywordNorm.isEmpty()) return false
        if (keywordNorm.length <= 1) return heardNorm == keywordNorm
        return heardNorm.contains(keywordNorm)
    }
}
