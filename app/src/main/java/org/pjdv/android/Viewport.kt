package org.pjdv.android

import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import androidx.compose.runtime.DisposableEffect
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.TextureView
import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.min

/** The texture and the pointer hit area occupy the same centered 16:9 rectangle. */
@Composable
internal fun Viewport(session: PreviewSession, modifier: Modifier = Modifier, guest: Boolean = false,
                      input: GuestBootstrap.SessionControl? = null) {
    if (guest && input != null) DisposableEffect(input) {
        val choreographer = Choreographer.getInstance()
        val main = Handler(Looper.getMainLooper())
        var attached = true
        var posted = false
        val frame = object : Choreographer.FrameCallback {
            override fun doFrame(stamp: Long) {
                posted = false
                if (attached && input.displayFrame(stamp)) {
                    posted = true
                    choreographer.postFrameCallback(this)
                }
            }
        }
        val startClock = Runnable {
            if (attached && !posted) {
                posted = true
                choreographer.postFrameCallback(frame)
            }
        }
        input.attachDisplayClock { main.post(startClock) }
        onDispose {
            attached = false
            input.attachDisplayClock(null)
            main.removeCallbacks(startClock)
            choreographer.removeFrameCallback(frame)
        }
    }
    val description = stringResource(if (guest) R.string.guest_screen else R.string.screen_desc)
    BoxWithConstraints(modifier.background(Color(0xff0d1719)), contentAlignment = Alignment.Center) {
        val viewportWidth = min(maxWidth.value, maxHeight.value * 16f / 9f).dp
        Box(Modifier.size(viewportWidth, viewportWidth * (9f / 16f))) {
            AndroidView(factory = { context ->
                object : TextureView(context), TextureView.SurfaceTextureListener {
                    private var binding: SurfaceBinding? = null

                    private var downX = 0f
                    private var downY = 0f
                    private var tapCandidate = false
                    private var pendingTap: Contact? = null
                    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

                    init {
                        isClickable = true
                        contentDescription = description
                        surfaceTextureListener = this
                    }

                    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                        binding = session.attach(texture, width, height)
                        if (guest) android.util.Log.i("PJDVGuest","guestSurface=attached width=$width height=$height")
                    }

                    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
                        binding?.let { session.resize(it, width, height) }
                    }

                    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                        val old = binding ?: return true
                        binding = null
                        session.detach(old)
                        if (guest) android.util.Log.i("PJDVGuest","guestSurface=detached")
                        return false
                    }

                    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit

                    override fun onTouchEvent(event: MotionEvent): Boolean {
                        if (guest || !session.playing || width <= 0 || height <= 0) return false
                        when (event.actionMasked) {
                            MotionEvent.ACTION_CANCEL -> {
                                tapCandidate = false
                                session.setContacts(emptyList())
                            }
                            MotionEvent.ACTION_UP -> {
                                session.setContacts(emptyList())
                                if (tapCandidate && withinSlop(event)) {
                                    pendingTap = contact(event, event.actionIndex)
                                    performClick()
                                }
                                tapCandidate = false
                            }
                            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN,
                            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_UP -> {
                                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                                    downX = event.x
                                    downY = event.y
                                    tapCandidate = true
                                } else if (event.pointerCount > 1 || !withinSlop(event)) {
                                    tapCandidate = false
                                }
                                val lifted = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
                                session.setContacts((0 until event.pointerCount).filter { it != lifted }.map { contact(event, it) })
                            }
                        }
                        return true
                    }

                    private fun withinSlop(event: MotionEvent): Boolean =
                        kotlin.math.abs(event.x - downX) <= slop && kotlin.math.abs(event.y - downY) <= slop

                    private fun contact(event: MotionEvent, i: Int) = Contact(event.getPointerId(i),
                        (event.getX(i) * 1280 / width).coerceIn(0f, 1279f),
                        (event.getY(i) * 720 / height).coerceIn(0f, 719f))

                    override fun performClick(): Boolean {
                        if (guest || !session.playing) return false
                        super.performClick()
                        // Accessibility click has no pointer coordinates. Sample the viewport center.
                        session.registerTap(pendingTap ?: Contact(0, 640f, 360f))
                        pendingTap = null
                        return true
                    }
                }
            }, modifier = Modifier.fillMaxSize(), update = { it.contentDescription = description })
            if (guest && input!=null) androidx.compose.runtime.key(input) {
                AndroidView(factory = { GuestPadView(it,input) }, modifier = Modifier.fillMaxSize())
            }
            if (!guest && !session.everStarted) {
                Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    BrandMark(Modifier.size(52.dp), Color(0xff93e8d2))
                    Text(stringResource(R.string.clock_note), style = MaterialTheme.typography.labelMedium,
                        color = Color(0xffc1d5cd))
                }
            }
            if (!guest) Canvas(Modifier.fillMaxSize()) {
                for (contact in session.contacts) {
                    val point = Offset(contact.x * size.width / 1280, contact.y * size.height / 720)
                    drawCircle(Color.Black.copy(alpha = 0.65f), 13.dp.toPx(), point, style = Stroke(5.dp.toPx()))
                    drawCircle(Color.White, 13.dp.toPx(), point, style = Stroke(2.dp.toPx()))
                }
            }
        }
    }
}
