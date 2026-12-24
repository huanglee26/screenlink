package com.makitian.screenlink

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow

enum class Quality(val label: String, val hint: String, val longEdge: Int, val fps: Int, val maxBitrate: Int) {
    SMOOTH("Smooth", "Best for games: 720p at up to 60 fps", 1280, 60, 5_000_000),
    SHARP("Sharp", "Best for reading: 1080p at up to 30 fps", 1920, 30, 6_000_000),
    SAVER("Saver", "Mobile data: small picture at up to 60 fps, about 0.8 GB per hour per viewer", 848, 60, 1_600_000),
}

data class Viewer(val id: String, val name: String, val approved: Boolean, val status: String, val player: Int = 0, val asking: Boolean = false)

data class UiState(
    val running: Boolean = false,
    val link: String = "",
    val code: String = "",
    val online: Boolean = false,
    val sound: Boolean = false,
    val savingData: Boolean = false,
    val viewers: List<Viewer> = emptyList(),
    val error: String = "",
)

object Share { val state = MutableStateFlow(UiState()) }

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    var server: String
        get() = prefs.getString("server", null) ?: BuildConfig.SERVER_URL
        set(v) = prefs.edit().putString("server", tidy(v)).apply()
    var key: String
        get() = prefs.getString("key", null) ?: ""
        set(v) = prefs.edit().putString("key", v.trim()).apply()
    var quality: Quality
        get() = Quality.entries.getOrElse(prefs.getInt("quality", 0)) { Quality.SMOOTH }
        set(v) = prefs.edit().putInt("quality", v.ordinal).apply()

    var saveMobileData: Boolean
        get() = prefs.getBoolean("saveMobileData", true)
        set(v) = prefs.edit().putBoolean("saveMobileData", v).apply()

    /** The quality to really use: mobile uploads are often too slow for the bigger ones. */
    fun qualityFor(mobile: Boolean) = if (mobile && saveMobileData) Quality.SAVER else quality

    companion object {
        // Always https, so the host key is never sent unencrypted.
        fun tidy(v: String): String {
            val host = v.trim().substringAfter("://").substringBefore("/").substringBefore("#").lowercase()
            return if (host.isEmpty()) "" else "https://$host"
        }
    }
}
