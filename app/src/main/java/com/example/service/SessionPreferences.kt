package com.example.service

import android.content.Context

/**
 * تخزين محلي خفيف ومستمر لحالة الجلسة والإعدادات (المظهر، مدة الجلسة، وقت الانتهاء، حالة المراقبة)
 * حتى لا تضيع الحالة أو الألوان عند التنقل بين التطبيقات أو مسح التطبيق من الواجهة أو Recent Apps.
 */
object SessionPreferences {
    private const val PREFS_NAME = "tofas_assistant_prefs"
    private const val KEY_DARK_THEME = "dark_theme"
    private const val KEY_SESSION_HOURS = "session_hours"
    private const val KEY_SESSION_ENDS_AT = "session_ends_at"
    private const val KEY_MONITORING_ACTIVE = "monitoring_active"

    const val MIN_SESSION_HOURS = 1
    const val MAX_SESSION_HOURS = 72
    const val DEFAULT_SESSION_HOURS = 24

    internal fun normalizeDurationHours(hours: Int): Int {
        return hours.coerceIn(MIN_SESSION_HOURS, MAX_SESSION_HOURS)
    }

    internal fun isSessionExpired(endsAtMillis: Long?, nowMillis: Long = System.currentTimeMillis()): Boolean {
        if (endsAtMillis == null || endsAtMillis <= 0L) return true
        return nowMillis >= endsAtMillis
    }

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
            .getInt(KEY_SESSION_HOURS, DEFAULT_SESSION_HOURS)
        return normalizeDurationHours(raw)
    }

    fun saveSessionDurationHours(context: Context, hours: Int) {
        val normalized = normalizeDurationHours(hours)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_SESSION_HOURS, normalized)
            .apply()
    }

    fun loadRawSessionEndsAtMillis(context: Context): Long {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_SESSION_ENDS_AT, 0L)
    }

    fun loadActiveSessionEndsAtMillis(context: Context): Long? {
        val value = loadRawSessionEndsAtMillis(context)
        return if (!isSessionExpired(value)) value else null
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

    fun clearExpiredSession(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_SESSION_ENDS_AT, 0L)
            .putBoolean(KEY_MONITORING_ACTIVE, false)
            .apply()
    }
}
