package com.taocrypt.pureconnect

import android.content.Context
import org.json.JSONObject

/**
 * What CoreService does after a session drops: reconnect by itself, alert,
 * vibrate. The Flutter UI pushes it on start and whenever the settings
 * change (`setReconnectPolicy`); it is kept in this app's own preferences so
 * a session the UI is no longer around for (lightweight mode, the activity
 * killed in the background) still follows the latest settings.
 */
data class ReconnectPolicy(
    val autoReconnect: Boolean = false,
    val delaySec: Int = 5,
    val maxAttempts: Int = 20,
    val notifications: Boolean = true,
    val vibrate: Boolean = true,
) {
    companion object {
        private const val PREFS = "core_service"
        private const val KEY = "reconnect_policy"

        fun parse(json: String?): ReconnectPolicy {
            val j = runCatching { JSONObject(json ?: return ReconnectPolicy()) }.getOrNull() ?: return ReconnectPolicy()
            return ReconnectPolicy(
                autoReconnect = j.optBoolean("auto_reconnect", false),
                delaySec = j.optInt("delay", 5).coerceIn(1, 3600),
                maxAttempts = j.optInt("max", 20).coerceIn(1, 1000),
                notifications = j.optBoolean("notifications", true),
                vibrate = j.optBoolean("vibrate", true),
            )
        }

        fun load(ctx: Context): ReconnectPolicy =
            parse(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null))

        fun save(ctx: Context, json: String) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, json).apply()
        }

        /** Same as Dart `reconnectBackoff` (lib/core/reconnect.dart). */
        fun backoffDelay(base: Int, attempt: Int): Int {
            val b = base.coerceIn(1, 3600)
            if (attempt <= 3) return b
            val shift = (attempt - 3).coerceIn(0, 16)
            val cap = maxOf(b, 300)
            val v = b.toLong() shl shift
            return if (v > cap) cap else v.toInt()
        }
    }
}
