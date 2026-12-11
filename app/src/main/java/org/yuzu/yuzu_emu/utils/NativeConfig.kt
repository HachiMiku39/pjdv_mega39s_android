package org.yuzu.yuzu_emu.utils

import androidx.annotation.Keep

@Keep object NativeConfig {
    external fun initializeGlobalConfig()
    external fun setShort(key: String, value: Short)
    external fun getShort(key: String, global: Boolean): Short
    external fun getInt(key: String, global: Boolean): Int
    external fun setInt(key: String, value: Int)
    external fun setBoolean(key: String, value: Boolean)
    external fun getBoolean(key: String, global: Boolean): Boolean
}
@Keep object GameMetadata {
    external fun getProgramId(path: String): String
    external fun resetMetadata()
}
