package org.pjdv.android

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import java.io.File
import kotlin.math.roundToInt

/** Game and AutoPlay use separate processes. The flag file is shared by both. */
internal fun attachGameOverlayMenu(activity: Activity, frame: FrameLayout, pad: GuestPadView, hud: GamePerfHud,
                                   benchmark: GameBenchmark?, styleRequest: Int, uiScope: CoroutineScope) {
    val density = activity.resources.displayMetrics.density
    fun dp(value: Int) = (value * density).roundToInt()
    val hidden = File(activity.filesDir, "performance-hud.hidden")
    hud.enabledForPlayer = !hidden.exists()
    val anchor = TextView(activity).apply {
        text = "⋯"
        textSize = 23f
        gravity = Gravity.CENTER
        contentDescription = activity.getString(R.string.game_overlay_settings)
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply { setColor(0xa625272c.toInt()); cornerRadius = dp(16).toFloat() }
        isFocusable = false
    }
    val hudParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        Gravity.TOP or Gravity.END).apply { topMargin = dp(54); marginEnd = dp(6) }
    val anchorParams = FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply {
        topMargin = dp(4); marginEnd = dp(6)
    }
    frame.addView(hud, hudParams)
    frame.addView(anchor, anchorParams)
    anchor.setOnClickListener {
        val popup = PopupMenu(activity, anchor, Gravity.END)
        popup.menu.add(0, 1, 0, R.string.game_overlay_stats).apply {
            isCheckable = true; isChecked = hud.enabledForPlayer
        }
        popup.menu.add(0, 2, 1, if (pad.hasPhysicalController) R.string.game_overlay_controller_connected
                                else R.string.game_overlay_controller).apply {
            isCheckable = true; isChecked = pad.virtualControlsEnabled
        }
        popup.menu.add(0, 3, 2, R.string.game_overlay_haptics).apply {
            isCheckable = true; isChecked = pad.virtualHapticsEnabled
        }
        if (benchmark == null) {
            val status = runCatching { VisualStyleBackend.status() }.getOrDefault(0)
            val current = activity.getString(activeStyleLabel(styleRequest, status))
            popup.menu.add(0, 5, 3, activity.getString(R.string.visual_title) + " · " + current)
        }
        benchmark?.let { popup.menu.add(0, 4, 3, it.actionTitle) }
        popup.setOnMenuItemClickListener { item ->
            when(item.itemId) {
                1 -> {
                    val next = !hud.enabledForPlayer
                    val saved = runCatching { if (next) !hidden.exists() || hidden.delete()
                                            else hidden.exists() || hidden.createNewFile() }.getOrDefault(false)
                    if (saved) hud.enabledForPlayer = next
                    true
                }
                2 -> { pad.setVirtualControlsEnabled(!pad.virtualControlsEnabled); true }
                3 -> { pad.setVirtualHapticsEnabled(!pad.virtualHapticsEnabled); true }
                4 -> { benchmark?.menu(); true }
                5 -> { showStyleDialog(activity, uiScope); true }
                else -> false
            }
        }
        popup.show()
    }
}
