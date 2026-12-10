package com.example.data

import android.content.Context
import android.content.SharedPreferences
import com.example.model.DeviceRole
import com.example.model.ThemeMode
import java.util.UUID

class PreferencesManager(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("carelink_prefs", Context.MODE_PRIVATE)

    val installationId: String
        get() = synchronized(identityLock) {
            var id = prefs.getString("device_installation_id", null)
            if (id.isNullOrBlank()) {
                id = UUID.randomUUID().toString()
                prefs.edit().putString("device_installation_id", id).apply()
            }
            id
        }

    var role: DeviceRole
        get() {
            val name = prefs.getString("device_role", DeviceRole.NONE.name) ?: DeviceRole.NONE.name
            return try {
                DeviceRole.valueOf(name)
            } catch (_: Exception) {
                DeviceRole.NONE
            }
        }
        set(value) {
            prefs.edit().putString("device_role", value.name).apply()
        }

    var isRoleLocked: Boolean
        get() = prefs.getBoolean("is_role_locked", false)
        set(value) = prefs.edit().putBoolean("is_role_locked", value).apply()

    var isMonitoringPaused: Boolean
        get() = prefs.getBoolean("monitoring_paused", false)
        set(value) { check(prefs.edit().putBoolean("monitoring_paused", value).commit()) { "État de pause non enregistré" } }

    var roomName: String
        get() = prefs.getString("room_name", "Chambre 1") ?: "Chambre 1"
        set(value) = prefs.edit().putString("room_name", value).apply()

    var defaultSensitivityDb: Int
        get() = prefs.getInt("sensitivity_db", 55)
        set(value) = prefs.edit().putInt("sensitivity_db", value.coerceIn(35, 85)).apply()

    var minNoiseDurationMs: Int
        get() = prefs.getInt("min_noise_duration_ms", 300)
        set(value) = prefs.edit().putInt("min_noise_duration_ms", value.coerceIn(100, 5000)).apply()

    var isVibrationAlertEnabled: Boolean
        get() = prefs.getBoolean("vibrate_alert", true)
        set(value) = prefs.edit().putBoolean("vibrate_alert", value).apply()

    var isSoundAlertEnabled: Boolean
        get() = prefs.getBoolean("sound_alert", true)
        set(value) = prefs.edit().putBoolean("sound_alert", value).apply()

    var isAlertRepeatEnabled: Boolean
        get() = prefs.getBoolean("alert_repeat_enabled", false)
        set(value) = prefs.edit().putBoolean("alert_repeat_enabled", value).apply()

    var alertRepeatIntervalSeconds: Int
        get() = prefs.getInt("alert_repeat_interval_sec", 30)
        set(value) = prefs.edit().putInt("alert_repeat_interval_sec", value).apply()

    var mutedRoomIds: Set<String>
        get() = prefs.getStringSet("muted_room_ids", emptySet())?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet("muted_room_ids", value.toSet()).apply()

    fun isRoomMuted(roomId: String): Boolean = roomId in mutedRoomIds

    fun setRoomMuted(roomId: String, muted: Boolean): Set<String> {
        val next = mutedRoomIds.toMutableSet().apply { if (muted) add(roomId) else remove(roomId) }.toSet()
        mutedRoomIds = next
        return next
    }

    var deviceLabel: String
        get() = prefs.getString("device_label", "Poste veilleur") ?: "Poste veilleur"
        set(value) = prefs.edit().putString("device_label", value.take(80)).apply()
    var pinHash: String
        get() = prefs.getString("admin_pin", "") ?: ""
        set(value) = prefs.edit().putString("admin_pin", value).apply()
    var themeMode: ThemeMode
        get() = runCatching { ThemeMode.valueOf(prefs.getString("theme_mode", ThemeMode.DARK.name)!!) }.getOrDefault(ThemeMode.DARK)
        set(value) = prefs.edit().putString("theme_mode", value.name).apply()
    /** Consecutive wrong professional codes, persisted so that closing the app does not reset the delay. */
    var pinFailures: Int
        get() = prefs.getInt("pin_failures", 0)
        set(value) = prefs.edit().putInt("pin_failures", value.coerceAtLeast(0)).apply()
    var pinLockedUntil: Long
        get() = prefs.getLong("pin_locked_until", 0L)
        set(value) = prefs.edit().putLong("pin_locked_until", value).apply()
    var lastUpdateCheckMs: Long
        get() = prefs.getLong("last_update_check_ms", 0L)
        set(value) = prefs.edit().putLong("last_update_check_ms", value).apply()
    var dismissedUpdateVersion: String
        get() = prefs.getString("dismissed_update_version", "") ?: ""
        set(value) = prefs.edit().putString("dismissed_update_version", value).apply()
    companion object { private val identityLock = Any() }

    fun getThresholdForRoom(roomId: String): Int {
        return prefs.getInt("threshold_$roomId", defaultSensitivityDb)
    }

    fun setThresholdForRoom(roomId: String, thresholdDb: Int) {
        prefs.edit().putInt("threshold_$roomId", thresholdDb).apply()
    }
}
