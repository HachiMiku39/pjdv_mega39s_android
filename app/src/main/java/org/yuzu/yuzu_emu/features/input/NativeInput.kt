package org.yuzu.yuzu_emu.features.input

import androidx.annotation.Keep

@Keep interface YuzuInputDevice {
    fun getName(): String
    fun getGUID(): String
    fun getPort(): Int
    fun getSupportsVibration(): Boolean
    fun vibrate(intensity: Float)
    fun getAxes(): Array<Int>
    fun hasKeys(keys: IntArray): BooleanArray
}

@Keep object NativeInput {
    external fun onOverlayButtonEventImpl(port: Int, buttonId: Int, action: Int)
    external fun onOverlayJoystickEventImpl(port: Int, stick: Int, x: Float, y: Float)
    external fun onTouchPressed(id: Int, x: Float, y: Float)
    external fun onTouchMoved(id: Int, x: Float, y: Float)
    external fun onTouchReleased(id: Int)
}
