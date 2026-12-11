package org.yuzu.yuzu_emu.disk_shader_cache

import androidx.annotation.Keep
import org.yuzu.yuzu_emu.NativeLibrary

@Keep object DiskShaderCacheProgress {
    @Keep enum class LoadCallbackStage { Prepare, Build, Complete }
    @JvmStatic fun loadProgress(stage: Int, done: Int, total: Int) {
        NativeLibrary.activity()?.onShaderProgress(stage, done, total)
    }
}
