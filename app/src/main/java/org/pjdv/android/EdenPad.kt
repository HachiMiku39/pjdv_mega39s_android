package org.pjdv.android

import org.yuzu.yuzu_emu.features.input.NativeInput

/** Merge virtual and physical sources before sending real press/release transitions. */
internal class EdenPad : GamePadSink {
    override val supportsSticks = true
    var onConfirm: (() -> Unit)? = null
    var outputHeight = 720
    var enabled = false
        set(value) { if (!value && field) clearInput(); field = value }
    private val buttons = mutableMapOf<Long, Long>()
    private var aggregate = 0L
    private val touches = mutableMapOf<Int, Pair<Int, Int>>()
    private val axes = Array(2) { mutableMapOf<Long, Pair<Float,Float>>() }
    private val sentAxes = Array(2) { 0f to 0f }

    override fun setStick(source: Long, stick: Int, x: Float, y: Float) {
        if (!enabled) return
        val values = axes[stick]
        if (x == 0f && y == 0f) values.remove(source) else values[source] = x to y
        val next = values.values.maxByOrNull { it.first*it.first + it.second*it.second } ?: (0f to 0f)
        if (next != sentAxes[stick]) {
            NativeInput.onOverlayJoystickEventImpl(0,stick,next.first,next.second)
            sentAxes[stick] = next
        }
    }

    override fun setButtons(source: Long, mask: Long) {
        if (!enabled) return
        if (mask == 0L) buttons.remove(source) else buttons[source] = mask
        val next = buttons.values.fold(0L) { union, value -> union or value }
        val changed = aggregate xor next
        if (changed and next and 1L != 0L) onConfirm?.invoke()
        for (bit in 0 until 22) {
            val key = 1L shl bit
            if (changed and key != 0L) NativeInput.onOverlayButtonEventImpl(0, bit, if (next and key != 0L) 1 else 0)
        }
        aggregate = next
    }
    override fun setTouches(triples: IntArray) {
        if (!enabled) return
        val next = mutableMapOf<Int, Pair<Int, Int>>()
        for (i in triples.indices step 3) {
            val id = triples[i]
            val position = triples[i + 1] to triples[i + 2]
            if (id !in touches) NativeInput.onTouchPressed(id, position.first * outputHeight / 720f, position.second * outputHeight / 720f)
            else if (touches[id] != position) NativeInput.onTouchMoved(id, position.first * outputHeight / 720f, position.second * outputHeight / 720f)
            next[id] = position
        }
        for (id in touches.keys - next.keys) NativeInput.onTouchReleased(id)
        touches.clear()
        touches.putAll(next)
    }
    override fun clearInput() {
        for (key in buttons.keys.toList()) setButtons(key, 0L)
        for (stick in 0..1) for (source in axes[stick].keys.toList()) setStick(source,stick,0f,0f)
        setTouches(intArrayOf())
    }
}
