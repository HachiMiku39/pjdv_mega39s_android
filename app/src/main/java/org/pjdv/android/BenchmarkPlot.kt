package org.pjdv.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import java.util.Locale
import kotlin.math.roundToInt

/** Only constructed after the player requests results. No WebView or network access. */
internal class BenchmarkPlot(context: Context) : View(context) {
    private val path = Path()
    private var points: List<DoubleArray> = emptyList()
    private val density = context.resources.displayMetrics.density
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private var cursor = 0
    var channel = 0
        set(value) { field=value; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val values = points.getOrNull(channel) ?: return
        var low = Double.POSITIVE_INFINITY
        var high = Double.NEGATIVE_INFINITY
        for (n in values) if (n.isFinite()) {
            if (n < low) low = n
            if (n > high) high = n
        }
        ink.color = Color.WHITE
        ink.textSize = 12f * density
        val v = values[cursor]
        val label = if (v.isFinite()) String.format(Locale.ROOT, "%.2f",v) else "—"
        canvas.drawText((cursor+24).toString() + "–" + (cursor+25) + " s   ·   " + label,
            8*density,18*density,ink)
        if (!low.isFinite()) return
        val span = (high-low).coerceAtLeast(1.0)
        val top = 32*density
        val bottom = height-19*density
        fun x(i: Int) = 8*density + (width-16*density)*i/189f
        fun y(value: Double) = bottom - ((value-low)/span).toFloat()*(bottom-top)
        ink.textAlign = Paint.Align.RIGHT
        canvas.drawText(String.format(Locale.ROOT,"%.1f – %.1f",low,high),width-8*density,18*density,ink)
        canvas.drawText("214 s",width-8*density,height-4*density,ink)
        ink.textAlign = Paint.Align.LEFT
        canvas.drawText("24 s",8*density,height-4*density,ink)
        ink.strokeWidth = density
        ink.color = 0xff43556a.toInt()
        for (i in 0..3) {
            val h = top + i*(bottom-top)/3
            canvas.drawLine(x(0),h,x(189),h,ink)
        }
        ink.color = Color.WHITE
        canvas.drawLine(x(cursor),top,x(cursor),bottom,ink)
        path.reset()
        var move = true
        values.forEachIndexed { i, value ->
            if (value.isFinite()) {
                if (move) path.moveTo(x(i),y(value)) else path.lineTo(x(i),y(value))
                move=false
            } else move=true
        }
        ink.style = Paint.Style.STROKE
        ink.strokeWidth = 1.6f*density
        ink.color = 0xff64e2d2.toInt()
        canvas.drawPath(path,ink)
        ink.style = Paint.Style.FILL
        if (v.isFinite()) canvas.drawCircle(x(cursor),y(v),3*density,ink)
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when(event.actionMasked) {
            MotionEvent.ACTION_DOWN -> parent.requestDisallowInterceptTouchEvent(true)
            MotionEvent.ACTION_UP -> { parent.requestDisallowInterceptTouchEvent(false); performClick() }
            MotionEvent.ACTION_CANCEL -> { parent.requestDisallowInterceptTouchEvent(false); return true }
        }
        cursor = ((event.x - 8*density) / (width-16*density).coerceAtLeast(1f) * 189f)
            .roundToInt().coerceIn(0,189)
        invalidate()
        return true
    }

    companion object {
        fun dialog(context: Context, summary: String, metrics: BenchmarkMetrics, samples: JSONArray): View {
            val points = List(4) { DoubleArray(190) { Double.NaN } }
            if (metrics.complete) {
                points[0].fill(0.0)
                metrics.times.forEachIndexed { index,t ->
                    val i = ((t - BENCH_FROM) / 1_000_000_000L).toInt()
                    points[0][i]++
                    if (index > 0) {
                        val gap = (t - metrics.times[index-1]) / 1e6
                        if (!points[1][i].isFinite() || points[1][i] < gap) points[1][i] = gap
                    }
                }
            }
            for (i in 0 until samples.length()) {
                val p = samples.getJSONObject(i)
                val second = p.getDouble("s").toInt() - 24
                points[2][second] = p.optDouble("battery_c")
                points[3][second] = p.optDouble("rss_mib")
            }
            val d = context.resources.displayMetrics.density
            val plot = BenchmarkPlot(context).apply {
                this.points = points
                setBackgroundColor(0xff101c2a.toInt())
                channel = if (metrics.complete) 0 else 2
            }
            val choices = LinearLayout(context)
            val labels = listOf("FPS","Max ms","Batt °C","RSS MiB")
            labels.forEachIndexed { index, text ->
                val tab = TextView(context).apply {
                    this.text = text
                    textSize = 12f
                    gravity = android.view.Gravity.CENTER
                    isEnabled = metrics.complete || index >= 2
                    setTextColor(if (isEnabled) Color.WHITE else Color.GRAY)
                    setBackgroundColor(if (index == plot.channel) 0xff19685e.toInt() else 0xff233244.toInt())
                    setOnClickListener {
                        choices.getChildAt(plot.channel).setBackgroundColor(0xff233244.toInt())
                        plot.channel = index
                        plot.contentDescription = text
                        setBackgroundColor(0xff19685e.toInt())
                    }
                }
                choices.addView(tab,LinearLayout.LayoutParams(0,(44*d).roundToInt(),1f))
            }
            plot.contentDescription = labels[plot.channel]
            val layout = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                val pad = (16*d).roundToInt()
                setPadding(pad,0,pad,0)
                addView(TextView(context).apply { text=summary; setPadding(0,pad/2,0,pad/2) })
                addView(choices)
                addView(plot,LinearLayout.LayoutParams(-1,(128*d).roundToInt()))
            }
            return ScrollView(context).apply { addView(layout) }
        }
    }
}
