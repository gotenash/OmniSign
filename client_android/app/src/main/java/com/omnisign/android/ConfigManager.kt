package com.omnisign.android

import android.content.Context
import android.provider.Settings
import android.util.Log

/**
 * Gère la configuration persistante du client Android (équivalent de setup.txt).
 */
class ConfigManager(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val defaultDeviceId: String = try {
        val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        if (!androidId.isNullOrBlank()) "android-${androidId.take(8)}" else "android-device"
    } catch (e: Exception) {
        Log.w("ConfigManager", "Impossible de lire ANDROID_ID", e)
        "android-device"
    }

    var serverUrl: String
        get() = prefs.getString(KEY_SERVER_URL, "")?.trim()?.trimEnd('/') ?: ""
        set(value) = prefs.edit().putString(KEY_SERVER_URL, value.trim().trimEnd('/')).apply()

    var deviceId: String
        get() = prefs.getString(KEY_DEVICE_ID, defaultDeviceId)?.ifBlank { defaultDeviceId } ?: defaultDeviceId
        set(value) = prefs.edit().putString(KEY_DEVICE_ID, value.trim()).apply()

    var apiKey: String
        get() = prefs.getString(KEY_API_KEY, "ma_cle_secrete_123") ?: "ma_cle_secrete_123"
        set(value) = prefs.edit().putString(KEY_API_KEY, value.trim()).apply()

    /** "auto", "landscape", or "portrait" */
    var orientation: String
        get() = prefs.getString(KEY_ORIENTATION, "auto") ?: "auto"
        set(value) = prefs.edit().putString(KEY_ORIENTATION, value).apply()

    fun isConfigured(): Boolean = serverUrl.isNotBlank()

    companion object {
        private const val PREFS_NAME = "omnisign_prefs"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_ORIENTATION = "orientation"
    }
}
