package com.example.service

import android.content.Context

/**
 * تخزين محلي خفيف ومستمر لحالة الجلسة والإعدادات (المظهر، مدة الجلسة، وقت الانتهاء، حالة المراقبة)
 * حتى لا تضيع الحالة أو الألوان عند التنقل بين التطبيقات أو مسح التطبيق من الواجهة.
 */
object SessionPreferences {
    private const val PREFS_NAME = "tofas_assistant_prefs"
    private const val KEY_DARK_THEME = "dark_theme"
    private const val KEY_SESSION_HOURS = "session_hours"
    private const val KEY_SESSION_ENDS_AT = "session_ends_at"
    private const val KEY_MONITORING_ACTIVE = "monitoring_active"

    fun loadDarkTheme(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_DARK_THEME, true)
    }

    fun saveDarkTheme(context: Context, isDark: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DARK_THEME, isDark)
            .apply()
    }

    fun loadSessionDurationHours(context: Context): Int {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_SESSION_HOURS, 24)
        return if (raw == 48) 48 else 24
    }

    fun saveSessionDurationHours(context: Context, hours: Int) {
        val normalized = if (hours == 48) 48 else 24
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_SESSION_HOURS, normalized)
            .apply()
    }

    fun loadActiveSessionEndsAtMillis(context: Context): Long? {
        val value = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_SESSION_ENDS_AT, 0L)
        return if (value > System.currentTimeMillis()) value else null
    }

    fun saveSessionEndsAtMillis(context: Context, endsAtMillis: Long?) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_SESSION_ENDS_AT, endsAtMillis ?: 0L)
            .apply()
    }

    fun loadMonitoringActive(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_MONITORING_ACTIVE, false)
    }

    fun saveMonitoringActive(context: Context, active: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_MONITORING_ACTIVE, active)
            .apply()
    }
}
