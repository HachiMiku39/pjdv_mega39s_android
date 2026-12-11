package org.pjdv.android

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.IOException
import kotlin.math.roundToInt

class VirtualPadEditorActivity : ComponentActivity() {
    companion object {
        fun open(context: Context) = context.startActivity(Intent(context, VirtualPadEditorActivity::class.java))
    }
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguagePreference.wrapContext(newBase))
    }
    private lateinit var profile: VirtualPadProfile
    private val layout = VirtualPadLayout()
    private var selected by mutableIntStateOf(0)
    private var revision by mutableIntStateOf(0)

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        profile = savedInstanceState?.getByteArray("layout")?.let { runCatching { VirtualPadProfile.decode(it) }.getOrNull() }
            ?: VirtualPadProfile.load(filesDir)
        selected = savedInstanceState?.getInt("selected")?.coerceIn(0,17) ?: 0
        layout.bind(profile)
        setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                    val currentRevision = revision
                    val size = remember(selected,currentRevision) { profile.scale[selected] }
                    val sizeLabel = stringResource(R.string.pad_size_percent,(size*100).roundToInt())
                    val controlLabel = VirtualPadLayout.label(selected)
                    var choices by remember { mutableStateOf(false) }
                    Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.displayCutout)
                        .padding(horizontal=8.dp), verticalAlignment=Alignment.CenterVertically) {
                        Box {
                            TextButton(onClick={choices=true}) { Text(VirtualPadLayout.label(selected)+" ▾") }
                            DropdownMenu(expanded=choices, onDismissRequest={ choices=false }) {
                                for (id in 0 until VirtualPadProfile.COUNT) {
                                    DropdownMenuItem(text={ Text(VirtualPadLayout.label(id)) }, onClick={
                                        selected=id; choices=false
                                    })
                                }
                            }
                        }
                        Text(sizeLabel)
                        Slider(value=size,onValueChange={
                            layout.resize(selected,(it*100).roundToInt()/100f); revision++
                        },valueRange=.5f..2f,modifier=Modifier.weight(1f).padding(horizontal=8.dp)
                            .semantics { contentDescription="$controlLabel, $sizeLabel" })
                        TextButton(onClick={ profile.reset(); layout.bind(profile); revision++ }) {
                            Text(stringResource(R.string.pad_restore_layout))
                        }
                        Button(onClick={ saveLayout() }) { Text(stringResource(R.string.pad_save_layout)) }
                    }
                    AndroidView(factory={ context -> EditorCanvas(context,layout) { selected=it } },
                        update={ it.updateSelection(selected,currentRevision) },
                        modifier=Modifier.fillMaxWidth().weight(1f).background(Color(0xff101c20)))
                    Text(stringResource(R.string.pad_layout_hint),style=MaterialTheme.typography.bodySmall,
                        modifier=Modifier.align(Alignment.CenterHorizontally).padding(4.dp))
                }
            }
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putByteArray("layout",profile.encode())
        outState.putInt("selected",selected)
    }
    private fun saveLayout() {
        for (id in 1 until VirtualPadProfile.COUNT) {
            val other = layout.sharedCenter(id)
            if (other>=0) {
                selected=id
                Toast.makeText(this,getString(R.string.pad_layout_overlap,
                    VirtualPadLayout.label(id),VirtualPadLayout.label(other)),Toast.LENGTH_LONG).show()
                return
            }
        }
        try {
            profile.save(filesDir)
            finish()
        } catch (failure: IOException) {
            Toast.makeText(this,R.string.pad_layout_save_error,Toast.LENGTH_LONG).show()
        }
    }
}

private class EditorCanvas(context: Context, private val layout: VirtualPadLayout,
                           private val select: (Int) -> Unit) : View(context) {
    private val drawing = VirtualPadDrawing()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var selected = 0
    private var revision = -1
    private var scale = 1f
    private var previewLeft = 0f
    private var previewTop = 0f
    private var gameWidth = 0
    private var gameHeight = 0
    private var dragging = -1
    private var pointer = -1
    private var grabX = 0f
    private var grabY = 0f

    init { contentDescription = context.getString(R.string.pad_layout_hint) }
    fun updateSelection(id: Int, value: Int) {
        if (selected!=id || revision!=value) {
            revision=value; selected=id; invalidate()
        }
    }
    private fun place() {
        // Project a full-size game surface into the preview left by the editing toolbar.
        val root = rootView
        gameWidth = minOf(root.width,(root.height*16L/9).toInt())
        gameHeight = (gameWidth*9.0/16).roundToInt()
        if (gameWidth<=0 || gameHeight<=0 || width<=0 || height<=0) return
        val safe = padSafeInsets(rootWindowInsets)
        val gx = (root.width-gameWidth)/2
        val gy = (root.height-gameHeight)/2
        layout.update(maxOf(0,safe.left-gx).toFloat(),maxOf(0,safe.top-gy).toFloat(),
            minOf(gameWidth,root.width-safe.right-gx).toFloat(),
            minOf(gameHeight,root.height-safe.bottom-gy).toFloat(),resources.displayMetrics.density)
        scale = minOf(width/gameWidth.toFloat(),height/gameHeight.toFloat())
        previewLeft = (width-scale*gameWidth)/2
        previewTop = (height-scale*gameHeight)/2
    }
    override fun onDraw(canvas: Canvas) {
        place()
        if (scale<=0 || gameWidth==0 || gameHeight==0) return
        canvas.save()
        canvas.translate(previewLeft,previewTop); canvas.scale(scale,scale)
        canvas.clipRect(0f,0f,gameWidth.toFloat(),gameHeight.toFloat())
        canvas.drawColor(0xff263b41.toInt())
        paint.color=0xff355058.toInt()
        for (division in 1..3) {
            val x=gameWidth*division/4f; val y=gameHeight*division/4f
            canvas.drawLine(x,0f,x,gameHeight.toFloat(),paint)
            canvas.drawLine(0f,y,gameWidth.toFloat(),y,paint)
        }
        drawing.draw(canvas,layout,true,selected=selected)
        canvas.restore()
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (scale<=0) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val x=(event.x-previewLeft)/scale; val y=(event.y-previewTop)/scale
                // An explicitly selected, stacked control can always be moved out.
                val selectedDistance = kotlin.math.hypot(x-layout.x(selected),y-layout.y(selected))
                val target = if (selectedDistance<=layout.radius(selected)*.6f) selected
                             else layout.controlAt(x,y,true)
                if (target<0) return false
                select(target); selected=target; dragging=target; pointer=event.getPointerId(0)
                grabX=x-layout.x(target); grabY=y-layout.y(target)
                parent.requestDisallowInterceptTouchEvent(true)
                invalidate()
            }
            MotionEvent.ACTION_MOVE,MotionEvent.ACTION_UP,MotionEvent.ACTION_POINTER_UP -> {
                val index=event.findPointerIndex(pointer)
                if (index>=0 && dragging>=0) {
                    val x=(event.getX(index)-previewLeft)/scale-grabX
                    val y=(event.getY(index)-previewTop)/scale-grabY
                    if (kotlin.math.hypot(x-layout.x(dragging),y-layout.y(dragging))>=1f)
                        layout.move(dragging,x,y)
                    invalidate()
                }
                if (event.actionMasked==MotionEvent.ACTION_UP ||
                    (event.actionMasked==MotionEvent.ACTION_POINTER_UP && event.actionIndex==index)) {
                    dragging=-1; pointer=-1
                    performClick()
                }
            }
            MotionEvent.ACTION_CANCEL -> { dragging=-1; pointer=-1 }
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }
}
