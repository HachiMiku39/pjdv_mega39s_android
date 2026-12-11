package org.yuzu.yuzu_emu.features.input.model

import androidx.annotation.Keep

@Keep class PlayerInput(val connected: Boolean, val buttons: Array<String>, val analogs: Array<String>,
    val motions: Array<String>, val vibrationEnabled: Boolean, val vibrationStrength: Int,
    val bodyColorLeft: Long, val bodyColorRight: Long, val buttonColorLeft: Long,
    val buttonColorRight: Long, val profileName: String, val useSystemVibrator: Boolean)
