package org.pjdv.android

import android.content.Context
import android.graphics.Canvas
import android.hardware.input.InputManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import kotlin.math.min

internal interface GamePadSink {
    fun setButtons(source: Long, mask: Long)
    val supportsSticks: Boolean get() = false
    fun setStick(source: Long, stick: Int, x: Float, y: Float) {}
    fun setTouches(triples: IntArray)
    fun clearInput()
}

/** Input surface for one foreground guest. Both virtual and physical keys use Switch positions. */
internal class GuestPadView(context: Context, private val control: GamePadSink) :
    View(context), InputManager.InputDeviceListener {
    constructor(context: Context, session: GuestBootstrap.SessionControl) : this(context, object: GamePadSink {
        override fun setButtons(source: Long, mask: Long) = session.setButtons(source, mask)
        override fun setTouches(triples: IntArray) = session.setTouches(triples)
        override fun clearInput() = session.clearInput()
    })
    companion object {
        const val gameTag="pjdv_guest_input"
        private const val virtualSource = -1L
    }
    var gameViewport: View? = null
    private val padOrigin = IntArray(2)
    private val viewportOrigin = IntArray(2)
    private val layout = VirtualPadLayout().apply { bind(VirtualPadProfile.load(context.filesDir)) }
    private val drawing = VirtualPadDrawing()
    private val manager=context.getSystemService(InputManager::class.java)
    private val contacts = VirtualPadContacts()
    private val stickX = FloatArray(2)
    private val stickY = FloatArray(2)
    private val keys=mutableMapOf<Int,Long>()
    private val preference = VirtualPadPreference(context.filesDir)
    private val hapticsPreference = VirtualPadHapticsPreference(context.filesDir)
    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }
    private val legacyChoice = context.getSharedPreferences("play_settings", Context.MODE_PRIVATE)
        .getBoolean("virtual_controls_enabled", true)
    var virtualControlsEnabled = preference.read(legacyChoice)
        private set
    var virtualHapticsEnabled = hapticsPreference.read(true)
        private set
    var hasPhysicalController = false
        private set
    val virtualControlsVisible get() = virtualControlsEnabled && !hasPhysicalController
    var onControllerStateChanged: (() -> Unit)? = null
    private fun hit(x: Float,y: Float) = if (virtualControlsVisible)
        layout.controlAt(x,y,control.supportsSticks) else -1

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed,l,t,r,b)
        updateSafeArea(rootWindowInsets)
    }
    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        updateSafeArea(insets)
        return super.onApplyWindowInsets(insets)
    }
    @Suppress("DEPRECATION")
    private fun updateSafeArea(insets: WindowInsets?) {
        // The pad may already be inset by the centered 16:9 game surface.
        // Only apply the part of an unsafe window edge that actually overlaps it.
        val root = rootView
        val origin = IntArray(2)
        val rootOrigin = IntArray(2)
        getLocationInWindow(origin)
        root.getLocationInWindow(rootOrigin)
        val x = origin[0]-rootOrigin[0]
        val y = origin[1]-rootOrigin[1]
        val safe = padSafeInsets(insets)
        layout.update(maxOf(0,safe.left-x).toFloat(),maxOf(0,safe.top-y).toFloat(),
            minOf(width,root.width-safe.right-x).toFloat(),minOf(height,root.height-safe.bottom-y).toFloat(),
            resources.displayMetrics.density)
        invalidate()
    }

    init {
        tag=gameTag
        isFocusableInTouchMode=true
        importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean = forwardKey(event) || super.dispatchKeyEvent(event)
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestFocus()
        manager.registerInputDeviceListener(this,null)
        updateDevices()
    }
    override fun onDetachedFromWindow() {
        manager.unregisterInputDeviceListener(this)
        reset()
        super.onDetachedFromWindow()
    }
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            reset()
        } else {
            layout.bind(VirtualPadProfile.load(context.filesDir))
            invalidate()
            val saved = preference.read(virtualControlsEnabled)
            if (saved != virtualControlsEnabled) {
                val wasVisible = virtualControlsVisible
                virtualControlsEnabled = saved
                visibilityChanged(wasVisible)
            }
            virtualHapticsEnabled = hapticsPreference.read(virtualHapticsEnabled)
        }
    }
    private fun reset() {
        keys.clear(); contacts.reset()
        stickX.fill(0f); stickY.fill(0f)
        control.clearInput(); invalidate()
    }
    fun setVirtualControlsEnabled(enabled: Boolean) {
        if (enabled == virtualControlsEnabled) return
        val wasVisible = virtualControlsVisible
        virtualControlsEnabled = enabled
        try {
            preference.save(enabled)
        } catch (failed: java.io.IOException) {
            Log.w("PJDVControls", "Could not persist the virtual controller setting", failed)
        }
        visibilityChanged(wasVisible)
    }
    fun setVirtualHapticsEnabled(enabled: Boolean) {
        if (enabled == virtualHapticsEnabled) return
        virtualHapticsEnabled = enabled
        try {
            hapticsPreference.save(enabled)
        } catch (failed: java.io.IOException) {
            Log.w("PJDVControls", "Could not persist the virtual haptics setting", failed)
        }
        if (enabled) pulseHaptic(light = true)
    }
    private fun pulseHaptic(light: Boolean = false) {
        if (!virtualHapticsEnabled) return
        val v = vibrator
        if (v != null && v.hasVibrator()) {
            val effect = if (Build.VERSION.SDK_INT >= 29) {
                VibrationEffect.createPredefined(if (light) VibrationEffect.EFFECT_TICK else VibrationEffect.EFFECT_CLICK)
            } else {
                VibrationEffect.createOneShot(if (light) 8L else 14L, if (light) 96 else 168)
            }
            v.vibrate(effect)
        } else {
            @Suppress("DEPRECATION")
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
        }
    }
    private fun visibilityChanged(wasVisible: Boolean) {
        if (wasVisible && !virtualControlsVisible) {
            contacts.hide()
            control.setButtons(virtualSource, 0)
            for (stick in 0..1) releaseStick(stick)
        }
        invalidate()
        onControllerStateChanged?.invoke()
    }
    private fun isPad(source: Int)=source and InputDevice.SOURCE_GAMEPAD==InputDevice.SOURCE_GAMEPAD ||
        source and InputDevice.SOURCE_JOYSTICK==InputDevice.SOURCE_JOYSTICK
    private fun updateDevices() {
        val connected=manager.inputDeviceIds.any { id ->
            val d=manager.getInputDevice(id) ?: return@any false
            if (d.isVirtual || !isPad(d.sources)) return@any false
            val external = if (Build.VERSION.SDK_INT >= 29) { if (d.isExternal) 1 else 0 } else -1
            val faceCount = if (external < 0) d.hasKeys(KeyEvent.KEYCODE_BUTTON_A,KeyEvent.KEYCODE_BUTTON_B,
                KeyEvent.KEYCODE_BUTTON_X,KeyEvent.KEYCODE_BUTTON_Y).count { it } else 0
            ControllerInputs.connected(d.isVirtual, isPad(d.sources), external,
                d.getMotionRange(MotionEvent.AXIS_X) != null && d.getMotionRange(MotionEvent.AXIS_Y) != null,
                faceCount,d.name)
        }
        if (connected != hasPhysicalController) {
            val wasVisible = virtualControlsVisible
            hasPhysicalController = connected
            visibilityChanged(wasVisible)
        }
    }
    override fun onInputDeviceAdded(deviceId: Int) = updateDevices()
    override fun onInputDeviceChanged(deviceId: Int) { releaseDevice(deviceId); updateDevices() }
    override fun onInputDeviceRemoved(deviceId: Int) { releaseDevice(deviceId); updateDevices() }
    private fun releaseDevice(id: Int) {
        keys.remove(id)
        control.setButtons(id.toLong()*2,0); control.setButtons(id.toLong()*2+1,0)
        for (stick in 0..1) control.setStick(id.toLong()*2,stick,0f,0f)
    }
    fun forwardKey(event: KeyEvent): Boolean {
        if (!hasWindowFocus() || (!isPad(event.source) && event.device?.let { isPad(it.sources) }!=true)) return false
        val bit=when(event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_B -> 0 // right (Xbox B, DualSense circle)
            KeyEvent.KEYCODE_BUTTON_A -> 1 // bottom
            KeyEvent.KEYCODE_BUTTON_Y -> 2
            KeyEvent.KEYCODE_BUTTON_X -> 3
            KeyEvent.KEYCODE_BUTTON_THUMBL -> 4
            KeyEvent.KEYCODE_BUTTON_THUMBR -> 5
            KeyEvent.KEYCODE_BUTTON_L1 -> 6
            KeyEvent.KEYCODE_BUTTON_R1 -> 7
            KeyEvent.KEYCODE_BUTTON_L2 -> 8
            KeyEvent.KEYCODE_BUTTON_R2 -> 9
            KeyEvent.KEYCODE_BUTTON_START -> 10
            KeyEvent.KEYCODE_BUTTON_SELECT -> 11
            KeyEvent.KEYCODE_DPAD_LEFT -> 12
            KeyEvent.KEYCODE_DPAD_UP -> 13
            KeyEvent.KEYCODE_DPAD_RIGHT -> 14
            KeyEvent.KEYCODE_DPAD_DOWN -> 15
            else -> return false
        }
        val before=keys[event.deviceId] ?: 0L
        val after=when(event.action) {
            KeyEvent.ACTION_DOWN -> before or (1L shl bit)
            KeyEvent.ACTION_UP -> before and (1L shl bit).inv()
            else -> return false
        }
        keys[event.deviceId]=after; control.setButtons(event.deviceId.toLong()*2,after)
        return true
    }
    fun forwardMotion(event: MotionEvent): Boolean {
        if (!hasWindowFocus() || event.actionMasked!=MotionEvent.ACTION_MOVE || !isPad(event.source)) return false
        val x=event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val y=event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        var mask=0L
        if(x < -.5f) mask=mask or (1L shl 12) else if(x > .5f) mask=mask or (1L shl 14)
        if(y < -.5f) mask=mask or (1L shl 13) else if(y > .5f) mask=mask or (1L shl 15)
        control.setButtons(event.deviceId.toLong()*2+1,mask)
        val device = event.device
        fun axis(which: Int): Float {
            val range = device?.getMotionRange(which, event.source) ?: device?.getMotionRange(which) ?: return 0f
            val value = event.getAxisValue(which)
            return if (kotlin.math.abs(value) <= range.flat) 0f else value.coerceIn(-1f, 1f)
        }
        val rightX = if (device?.getMotionRange(MotionEvent.AXIS_Z) != null) MotionEvent.AXIS_Z else MotionEvent.AXIS_RX
        val rightY = if (device?.getMotionRange(MotionEvent.AXIS_RZ) != null) MotionEvent.AXIS_RZ else MotionEvent.AXIS_RY
        val src = event.deviceId.toLong()*2
        control.setStick(src,0,axis(MotionEvent.AXIS_X),-axis(MotionEvent.AXIS_Y))
        control.setStick(src,1,axis(rightX),-axis(rightY))
        return true
    }
    private fun releaseStick(stick: Int) {
        stickX[stick] = 0f; stickY[stick] = 0f
        control.setStick(virtualSource,stick,0f,0f)
    }
    private fun updateStick(stick: Int,x: Float,y: Float) {
        val id = 16+stick
        val dx = (x-layout.x(id))/layout.radius(id)
        val dy = (layout.y(id)-y)/layout.radius(id) // Nintendo positive Y is up.
        val scale = ControllerInputs.stickScale(dx,dy)
        stickX[stick] = dx*scale; stickY[stick] = dy*scale
        control.setStick(virtualSource,stick,stickX[stick],stickY[stick])
    }
    override fun onDraw(canvas: Canvas) {
        if (virtualControlsVisible)
            drawing.draw(canvas,layout,control.supportsSticks,contacts,stickX,stickY)
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (width==0 || height==0 || !hasWindowFocus()) return false
        if (layout.unit<=0f) { reset(); return false }
        val action=event.actionMasked
        if (action==MotionEvent.ACTION_CANCEL) {
            contacts.reset()
            for (stick in 0..1) releaseStick(stick)
            control.setButtons(virtualSource,0); control.setTouches(intArrayOf()); invalidate()
            return true
        }
        val prevMask = contacts.buttonMask()
        var grabbedStick = false
        val i=event.actionIndex
        if (action==MotionEvent.ACTION_DOWN || action==MotionEvent.ACTION_POINTER_DOWN) {
            val x=event.getX(i); val y=event.getY(i); val id=event.getPointerId(i)
            val target = hit(x,y)
            if (target in 0..15) contacts.pressButton(id,target)
            else if (target>=16) { contacts.grabStick(id,target-16); grabbedStick = true }
        }
        val removed=if(action==MotionEvent.ACTION_POINTER_UP || action==MotionEvent.ACTION_UP) i else -1
        if (removed>=0) {
            val id=event.getPointerId(removed)
            val stick=contacts.release(id)
            if (stick>=0) releaseStick(stick)
        }
        val coords=IntArray(min(16,event.pointerCount)*3)
        val viewport = gameViewport ?: this
        getLocationInWindow(padOrigin)
        viewport.getLocationInWindow(viewportOrigin)
        var n=0
        for (j in 0 until event.pointerCount) {
            val id=event.getPointerId(j)
            if (j==removed || contacts.isSuppressed(id)) continue
            val stick=contacts.stickFor(id)
            if (stick>=0) updateStick(stick,event.getX(j),event.getY(j))
            else if (contacts.ownsButton(id)) {
                val next = hit(event.getX(j),event.getY(j))
                contacts.pressButton(id,if (next in 0..15) next else -1)
            } else if(n+3<=coords.size) {
                val x = event.getX(j) + padOrigin[0] - viewportOrigin[0]
                val y = event.getY(j) + padOrigin[1] - viewportOrigin[1]
                if (x < 0 || y < 0 || x >= viewport.width || y >= viewport.height) continue
                coords[n++]=id
                coords[n++]=(x * 1280 / viewport.width).toInt().coerceAtMost(1279)
                coords[n++]=(y * 720 / viewport.height).toInt().coerceAtMost(719)
            }
        }
        val nextMask = contacts.buttonMask()
        if ((nextMask and prevMask.inv()) != 0L) pulseHaptic(light = false)
        else if (grabbedStick) pulseHaptic(light = true)
        control.setButtons(virtualSource,nextMask); control.setTouches(coords.copyOf(n)); invalidate()
        return true
    }
}
