package org.pjdv.android

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.WindowInsets

@Suppress("DEPRECATION")
internal fun padSafeInsets(insets: WindowInsets?): Rect {
    val cut = insets?.displayCutout
    return Rect(maxOf(insets?.systemWindowInsetLeft ?: 0, cut?.safeInsetLeft ?: 0),
        maxOf(insets?.systemWindowInsetTop ?: 0, cut?.safeInsetTop ?: 0),
        maxOf(insets?.systemWindowInsetRight ?: 0, cut?.safeInsetRight ?: 0),
        maxOf(insets?.systemWindowInsetBottom ?: 0, cut?.safeInsetBottom ?: 0))
}

/** All coordinates and radii come from the same layout that resolves pointer events. */
internal class VirtualPadDrawing {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

    fun draw(canvas: Canvas, layout: VirtualPadLayout, withSticks: Boolean,
             contacts: VirtualPadContacts? = null, axesX: FloatArray? = null, axesY: FloatArray? = null,
             selected: Int = -1) {
        for (id in (if (withSticks) 17 else 15) downTo 0) {
            val x = layout.x(id); val y = layout.y(id); val r = layout.radius(id)
            val stick = id-16
            val pressed = if (stick>=0) contacts?.stickHeld(stick) else contacts?.isPressed(id)
            paint.color = if (pressed==true && stick<0) 0xb0378d80.toInt() else 0x88212b30.toInt()
            canvas.drawCircle(x,y,r,paint)
            val tx = x+(axesX?.getOrNull(stick) ?: 0f)*r*.58f
            val ty = y-(axesY?.getOrNull(stick) ?: 0f)*r*.58f
            if (stick>=0) {
                paint.color = if (pressed==true) 0xb0378d80.toInt() else 0x88849398.toInt()
                canvas.drawCircle(tx,ty,r*.43f,paint)
            }
            paint.textSize = if (stick>=0) r*.43f else r
            paint.color = Color.WHITE
            canvas.drawText(VirtualPadLayout.label(id),tx,ty-(paint.ascent()+paint.descent())/2,paint)
        }
        if (selected>=0) {
            paint.style=Paint.Style.STROKE; paint.strokeWidth=(layout.unit*.08f).coerceAtLeast(1f)
            paint.color=0xff6bf0cf.toInt()
            canvas.drawCircle(layout.x(selected),layout.y(selected),layout.radius(selected),paint)
            paint.style=Paint.Style.FILL
        }
    }
}
