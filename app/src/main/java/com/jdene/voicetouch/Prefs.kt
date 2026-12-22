package com.jdene.voicetouch

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    private const val FILE = "voice_touch_prefs"

    // 기본 트리거: 배민커넥트 배차 팝업 문구 + 앱 내 테스트 팝업 문구
    const val DEFAULT_TRIGGERS =
        "배달을 수락하세요, 신규 배달, 새 배달 콜, AI추천배차, 추천배차, 일반배차"

    // 음성 별칭(키워드): 말한 단어가 화면에 없을 때 수락/거절 버튼으로 폴백
    const val DEFAULT_ACCEPT = "수락, 잡아, 받아, 오케이, 고"
    const val DEFAULT_REJECT = "거절, 패스, 넘겨, 취소, 안가"

    const val DEFAULT_LISTEN_SECONDS = 6
    const val DEFAULT_COOLDOWN_SECONDS = 10

    // 상시 듣기 (항상 마이크 ON) — 배터리·오인식 주의 때문에 기본 OFF
    const val DEFAULT_CONTINUOUS_LISTEN = false

    fun get(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun triggers(ctx: Context): List<String> =
        split(get(ctx).getString("triggers", DEFAULT_TRIGGERS) ?: DEFAULT_TRIGGERS)

    fun acceptKeywords(ctx: Context): List<String> =
        split(get(ctx).getString("accept_keywords", DEFAULT_ACCEPT) ?: DEFAULT_ACCEPT)

    fun rejectKeywords(ctx: Context): List<String> =
        split(get(ctx).getString("reject_keywords", DEFAULT_REJECT) ?: DEFAULT_REJECT)

    fun listenSeconds(ctx: Context): Int =
        get(ctx).getInt("listen_seconds", DEFAULT_LISTEN_SECONDS).coerceIn(3, 15)

    fun cooldownSeconds(ctx: Context): Int =
        get(ctx).getInt("cooldown_seconds", DEFAULT_COOLDOWN_SECONDS).coerceIn(1, 120)

    fun cueSound(ctx: Context): Boolean = get(ctx).getBoolean("cue_sound", true)

    fun cueVibrate(ctx: Context): Boolean = get(ctx).getBoolean("cue_vibrate", true)

    fun aliasEnabled(ctx: Context): Boolean = get(ctx).getBoolean("alias_enabled", true)

    fun continuousListen(ctx: Context): Boolean =
        get(ctx).getBoolean("continuous_listen", DEFAULT_CONTINUOUS_LISTEN)

    fun setContinuousListen(ctx: Context, on: Boolean) {
        get(ctx).edit().putBoolean("continuous_listen", on).apply()
    }

    fun split(raw: String): List<String> =
        raw.split(',', '\n', ';', '/')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
}
