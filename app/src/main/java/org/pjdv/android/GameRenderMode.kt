package org.pjdv.android

import android.content.SharedPreferences

/** Height zero leaves the game's per-song handheld scene scale intact. */
enum class GameRenderMode(val height: Int, val fps: Int, val experimental: Boolean = false) {
    NATIVE_30(0, 30), NATIVE_60(0, 60), P720_30(720, 30), P720_60(720, 60),
    P1080_30(1080, 30), P1080_60(1080, 60, true);

    val outputHeight: Int get() = if (height == 0) 720 else height

    // A 720p scene can be reconstructed into the presentation surface by Vulkan.
    fun presentationHeight(width: Int, heightPx: Int): Int {
        if (height != 720) return outputHeight
        val units = minOf(width / 16, heightPx / 9).coerceIn(80, 120)
        return units * 9
    }

    fun save(settings: SharedPreferences) {
        settings.edit().putString(KEY, name).apply()
    }

    companion object {
        const val KEY = "render_mode"
        const val NOTE_120HZ_KEY = "note_120hz"
        fun legacy(height: Int): GameRenderMode = if (height == 1080) P1080_60 else P720_60
        fun read(settings: SharedPreferences): GameRenderMode {
            val id = settings.getString(KEY, null)
            return entries.firstOrNull { it.name == id } ?: legacy(settings.getInt("output_height", 720))
        }
        fun readNote120Hz(settings: SharedPreferences): Boolean =
            settings.getBoolean(NOTE_120HZ_KEY, false)
        fun saveNote120Hz(settings: SharedPreferences, enabled: Boolean) {
            settings.edit().putBoolean(NOTE_120HZ_KEY, enabled).apply()
        }
    }
}

internal object GameDisplayBackend {
    @JvmStatic external fun takeOfflineNotice(): Boolean
    @JvmStatic external fun configure(height: Int, fps: Int): Boolean
    @JvmStatic external fun setFramePacing(enabled: Boolean)
    @JvmStatic external fun setPhysicalRefreshHz(hz: Float)
    @JvmStatic external fun armDrawProbe()
    @JvmStatic external fun setNote120Hz(enabled: Boolean)
    @JvmStatic external fun armNoteProbe()
    @JvmStatic external fun noteCounters(): LongArray
    @JvmStatic external fun refreshWindowSize()
    @JvmStatic external fun beginTiming()
    @JvmStatic external fun endTiming(): LongArray
    @JvmStatic external fun presentCount(): Long
    @JvmStatic external fun timingCounters(): LongArray
}
