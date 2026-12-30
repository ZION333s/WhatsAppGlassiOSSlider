package io.github.sandip_mods.whatsappglass.pill

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import io.github.sandip_mods.whatsappglass.core.safe

/**
 * The lifted pill as a clear glass drop: it redraws the tabs under it,
 * magnified, and bends them at the edge with colour fringes.
 */
@SuppressLint("ViewConstructor")
internal class BubbleView(
    private val bar: ViewGroup,
    private val tabs: List<View>,
    private val pill: PillView,
    private val motion: PillMotion,
) : View(bar.context) {

    private val density = resources.displayMetrics.density
    private val node = RenderNode("glassBubble")
    private val shader = RuntimeShader(LENS)
    private val rest = Rect()
    private val state = FloatArray(4)
    private val tabRect = Rect()
    private val clip = Path()
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private var running = false

    private val tick = object : Runnable {
        override fun run() {
            safe("bubble") {
                // Room around the bar so the bubble can pop out of it.
                val pad = (48f * density).toInt()
                layout(-pad, -pad, bar.width + pad, bar.height + pad)
                running = motion.isMoving()
                if (!running) pill.alpha = 1f
                invalidate()
                if (running) postOnAnimation(this)
            }
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun start() {
        if (running) return
        running = true
        var v: View? = bar
        repeat(4) {
            (v as? ViewGroup)?.let {
                it.clipChildren = false
                it.clipToPadding = false
            }
            v = v?.parent as? View
        }
        bar.postOnAnimation(tick)
    }

    fun stop() {
        running = false
        bar.removeCallbacks(tick)
        removeCallbacks(tick)
        pill.alpha = 1f
    }

    override fun onDraw(canvas: Canvas) {
        safe("bubble draw") {
            val save = canvas.save()
            // Back to the bar's coordinates.
            canvas.translate(-left.toFloat(), -top.toFloat())
            drawBubble(canvas)
            canvas.restoreToCount(save)
        }
    }

    private fun drawBubble(canvas: Canvas) {
        if (!canvas.isHardwareAccelerated) return
        if (!motion.sample(SystemClock.uptimeMillis(), rest, state)) return
        val lift = state[3]
        if (lift < 0.02f) {
            pill.alpha = 1f
            return
        }
        pill.alpha = 1f - lift
        val w = (rest.width() * state[1]).toInt()
        val h = (rest.height() * state[2]).toInt()
        if (w <= 0 || h <= 0) return
        val left = rest.exactCenterX() + state[0] - w / 2f
        val top = rest.exactCenterY() - h / 2f
        val radius = minOf(w, h) * 0.5f
        val dark = (pill.color shr 16 and 0xFF) > 128

        node.setPosition(0, 0, w, h)
        val c = node.beginRecording()
        try {
            c.drawColor(if (dark) 0xFF2C2C30.toInt() else 0xFFF2F2F7.toInt())
            c.translate(w / 2f, h / 2f)
            val zoom = 1f + 0.25f * lift
            c.scale(zoom, zoom)
            c.translate(-(left + w / 2f), -(top + h / 2f))
            // Like the demo: everything seen through the drop takes the accent colour.
            val accent = android.graphics.Paint().apply {
                colorFilter = android.graphics.PorterDuffColorFilter(
                    0xFF21C063.toInt(), android.graphics.PorterDuff.Mode.SRC_IN,
                )
            }
            val tinted = c.saveLayer(null, accent)
            for (tab in tabs) {
                tabRect.set(0, 0, tab.width, tab.height)
                bar.offsetDescendantRectToMyCoords(tab, tabRect)
                val save = c.save()
                c.translate(tabRect.left.toFloat(), tabRect.top.toFloat())
                tab.draw(c)
                c.restoreToCount(save)
            }
            c.restoreToCount(tinted)
        } finally {
            node.endRecording()
        }
        shader.setFloatUniform("size", w.toFloat(), h.toFloat())
        shader.setFloatUniform("radius", radius)
        shader.setFloatUniform("band", 14f * density * lift)
        shader.setFloatUniform("amount", 16f * density * lift)
        node.setRenderEffect(RenderEffect.createRuntimeShaderEffect(shader, "content"))

        val save = canvas.save()
        canvas.translate(left, top)
        clip.rewind()
        clip.addRoundRect(0f, 0f, w.toFloat(), h.toFloat(), radius, radius, Path.Direction.CW)
        canvas.clipPath(clip)
        canvas.drawRenderNode(node)
        canvas.restoreToCount(save)

        // Light catching the rim: bright on top and bottom, faint on the sides.
        val alpha = (lift * if (dark) 120 else 200).toInt()
        rim.shader = android.graphics.LinearGradient(
            0f, top, 0f, top + h,
            intArrayOf(alpha shl 24 or 0xFFFFFF, 0x18FFFFFF, alpha shl 24 or 0xFFFFFF),
            null, Shader.TileMode.CLAMP,
        )
        canvas.drawRoundRect(left, top, left + w, top + h, radius, radius, rim)
    }

    private companion object {
        const val LENS = """
uniform shader content;
uniform float2 size;
uniform float radius;
uniform float band;
uniform float amount;

half4 main(float2 p) {
    float2 c = p - size * 0.5;
    float2 q = abs(c) - (size * 0.5 - radius);
    float d = -(length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius);
    if (band <= 0.0 || d >= band) return content.eval(p);
    float2 n = sign(c) * (max(q.x, q.y) > 0.0
        ? normalize(max(q, 0.0))
        : (q.x > q.y ? float2(1.0, 0.0) : float2(0.0, 1.0)));
    float t = 1.0 - clamp(d / band, 0.0, 1.0);
    float2 off = -n * t * t * amount;
    half4 r = content.eval(p + off * 1.25);
    half4 g = content.eval(p + off);
    half4 b = content.eval(p + off * 0.75);
    return half4(r.r, g.g, b.b, g.a);
}
"""
    }
}
