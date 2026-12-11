package org.pjdv.android

import android.content.SharedPreferences

/** Height zero leaves the game's per-song handheld scene scale intact. */
enum class GameRenderMode(val height: Int, val fps: Int, val experimental: Boolean = false) {
    NATIVE_30(0, 30), NATIVE_60(0, 60), P720_30(720, 30), P720_60(720, 60),
    P1080_30(1080, 30), P1080_60(1080, 60, true);

    val outputHeight: Int get() = if (height == 0) 720 else height

    fun save(settings: SharedPreferences) {
        settings.edit().putString(KEY, name).apply()
    }

    companion object {
        const val KEY = "render_mode"
        fun legacy(height: Int): GameRenderMode = if (height == 1080) P1080_60 else P720_60
        fun read(settings: SharedPreferences): GameRenderMode {
            val id = settings.getString(KEY, null)
            return entries.firstOrNull { it.name == id } ?: legacy(settings.getInt("output_height", 720))
        }
    }
}

internal object GameDisplayBackend {
    @JvmStatic external fun configure(height: Int, fps: Int): Boolean
    @JvmStatic external fun presentCount(): Long
}
