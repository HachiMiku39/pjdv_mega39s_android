package org.yuzu.yuzu_emu.applets.keyboard

import androidx.annotation.Keep
import org.yuzu.yuzu_emu.NativeLibrary

@Keep object SoftwareKeyboard {
    @Keep class KeyboardConfig {
        @JvmField var header_text: String? = null
        @JvmField var sub_text: String? = null
        @JvmField var guide_text: String? = null
        @JvmField var initial_text: String? = null
        @JvmField var ok_text: String? = null
        @JvmField var min_text_length = 0
        @JvmField var max_text_length = 0
        @JvmField var type = 0
        @JvmField var password_mode = 0
        @JvmField var text_draw_type = 0
        @JvmField var key_disable_flags = 0
        @JvmField var initial_cursor_position = 0
        @JvmField var left_optional_symbol_key: Short = 0
        @JvmField var right_optional_symbol_key: Short = 0
        @JvmField var use_blur_background = false
        @JvmField var enable_backspace_button = true
        @JvmField var enable_return_button = false
        @JvmField var disable_cancel_button = false
    }
    @Keep class KeyboardData(val result: Int, val text: String)
    @JvmStatic fun executeNormal(config: KeyboardConfig): KeyboardData =
        NativeLibrary.activity()?.requestText(config) ?: KeyboardData(1, "")
    @JvmStatic fun executeInline(config: KeyboardConfig) {
        val result = executeNormal(config)
        if (result.result == 0) NativeLibrary.submitInlineKeyboardText(result.text)
        NativeLibrary.submitInlineKeyboardInput(if (result.result == 0) 66 else 4)
    }
}
