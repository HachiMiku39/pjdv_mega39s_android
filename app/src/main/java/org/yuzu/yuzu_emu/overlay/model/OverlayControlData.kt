package org.yuzu.yuzu_emu.overlay.model

import androidx.annotation.Keep

@Keep class OverlayControlData(val id: String, val enabled: Boolean, val landscapePosition: Pair<Double, Double>,
    val portraitPosition: Pair<Double, Double>, val foldablePosition: Pair<Double, Double>, val individualScale: Float)
