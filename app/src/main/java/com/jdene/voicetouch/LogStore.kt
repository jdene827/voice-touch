package com.jdene.voicetouch

import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LogEntry(
    val time: Long,
    val packageName: String,
    val trigger: String,
    val heard: String,
    val matchedText: String,
    val action: String,   // "클릭" / "슬라이드 (L→R)" / "없음"
    val method: String,   // "ACTION_CLICK" / "제스처 탭" / "dispatchGesture" / "-"
    val bounds: String,   // "[l,t][r,b]"
    val success: Boolean,
    val note: String
)

object LogStore {
    private const val KEY = "exec_log_v1"
    const val ACTION_LOG_UPDATED = "com.jdene.voicetouch.LOG_UPDATED"
    private const val MAX_KEEP = 30

    fun load(ctx: Context): List<LogEntry> {
        val raw = Prefs.get(ctx).getString(KEY, null) ?: return emptyList()
        val out = ArrayList<LogEntry>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    LogEntry(
                        time = o.optLong("time"),
                        packageName = o.optString("pkg"),
                        trigger = o.optString("trigger"),
                        heard = o.optString("heard"),
                        matchedText = o.optString("matched"),
                        action = o.optString("action"),
                        method = o.optString("method"),
                        bounds = o.optString("bounds"),
                        success = o.optBoolean("success"),
                        note = o.optString("note")
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    fun add(ctx: Context, e: LogEntry) {
        val list = ArrayList<LogEntry>()
        list.add(e)
        list.addAll(load(ctx))
        val arr = JSONArray()
        for (x in list.take(MAX_KEEP)) {
            val o = JSONObject()
            o.put("time", x.time)
            o.put("pkg", x.packageName)
            o.put("trigger", x.trigger)
            o.put("heard", x.heard)
            o.put("matched", x.matchedText)
            o.put("action", x.action)
            o.put("method", x.method)
            o.put("bounds", x.bounds)
            o.put("success", x.success)
            o.put("note", x.note)
            arr.put(o)
        }
        Prefs.get(ctx).edit().putString(KEY, arr.toString()).apply()
        try {
            ctx.sendBroadcast(Intent(ACTION_LOG_UPDATED).setPackage(ctx.packageName))
        } catch (_: Throwable) {
        }
    }

    fun clear(ctx: Context) {
        Prefs.get(ctx).edit().remove(KEY).apply()
        try {
            ctx.sendBroadcast(Intent(ACTION_LOG_UPDATED).setPackage(ctx.packageName))
        } catch (_: Throwable) {
        }
    }

    fun formatTime(t: Long): String =
        SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date(t))
}
