package com.marvis.ai.ui.orb

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.lerp
import com.marvis.ai.hologram.Holo3D
import com.marvis.ai.hologram.Mesh
import com.marvis.ai.hologram.MeshBuilder
import com.marvis.ai.hologram.Projected
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

private val Amber = Color(0xFFFFB300)
private val Deep = Color(0xFFFF6F00)
private val Hot = Color(0xFFFFE082)
private const val TAU = (2 * PI).toFloat()

/** A wireframe sphere: 4 latitude rings and 6 great circles through the poles (about 280 edges, cheap to draw every frame). */
private fun sphereMesh(): Mesh {
    val b = MeshBuilder()
    for (lat in floatArrayOf(-0.8f, -0.4f, 0f, 0.4f, 0.8f)) {
        b.ring(0f, sin(lat), 0f, cos(lat), 28, 'y')
    }
    for (k in 0 until 6) {
        val phi = (PI * k / 6).toFloat()
        var first = -1
        var prev = -1
        for (s in 0..28) {
            val t = (TAU * s / 28)
            val id = b.v(cos(t) * cos(phi), sin(t), cos(t) * sin(phi))
            if (first < 0) first = id
            if (prev >= 0) b.e(prev, id)
            prev = id
        }
    }
    return b.build(1f)
}

/** About 65 drifting golden specks. Plain arrays, updated in place: no allocation per frame. */
private class Particles(val n: Int) {
    val ang = FloatArray(n); val rad = FloatArray(n); val spd = FloatArray(n)
    val size = FloatArray(n); val swirl = FloatArray(n); val hot = BooleanArray(n)
    var last = 0f

    init { for (i in 0 until n) respawn(i, spread = true) }

    private fun respawn(i: Int, spread: Boolean) {
        ang[i] = Random.nextFloat() * TAU
        rad[i] = if (spread) 0.3f + Random.nextFloat() * 1.0f else 0.3f
        spd[i] = 0.10f + Random.nextFloat() * 0.22f
        size[i] = 1.2f + Random.nextFloat() * 2.4f
        swirl[i] = (Random.nextFloat() - 0.5f) * 0.35f
        hot[i] = Random.nextBoolean()
    }

    fun update(dt: Float, boost: Float) {
        for (i in 0 until n) {
            rad[i] += spd[i] * dt * (1f + boost * 2.2f)
            ang[i] += swirl[i] * dt
            if (rad[i] > 1.35f) respawn(i, spread = false)
        }
    }
}

private fun smooth(x: Float): Float { val c = x.coerceIn(0f, 1f); return c * c * (3 - 2 * c) }

/**
 * The centrepiece. Native Canvas only (no WebView, no video), one pass per frame.
 *  [level]  0..1 loudness: Marvis's own voice while speaking, otherwise yours, so the orb breathes with the conversation.
 *  [boot]   0..1 launch animation: a core dot grows, rings appear, then the wireframe and the particles.
 *  [hold]   0..1 progress of the press-and-hold gesture (opens the control panel at 1).
 */
@Composable
fun GoldenOrb(level: () -> Float, boot: Float, hold: Float, modifier: Modifier = Modifier) {
    val mesh = remember { sphereMesh() }
    val proj = remember { Projected(mesh.vertexCount) }
    val particles = remember { Particles(65) }
    var frame by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) { while (true) withFrameNanos { frame = it } }

    Canvas(modifier) {
        val t = frame / 1_000_000_000f                   // read inside the draw scope: only the DRAW phase re-runs, never recomposition
        val amp = level().coerceIn(0f, 1f)
        val c = center
        val unit = size.minDimension
        val dot = smooth(boot / 0.30f)
        val rings = smooth((boot - 0.25f) / 0.45f)
        val wire = smooth((boot - 0.45f) / 0.40f)
        val dust = smooth((boot - 0.60f) / 0.40f)
        val r = unit * 0.25f * (1f + 0.02f * sin(t * 1.6f)) * (1f + 0.12f * amp)

        // 1. drifting particles, behind everything
        val dt = (t - particles.last).coerceIn(0f, 0.05f)
        particles.last = t
        particles.update(dt, amp)
        val field = unit * 0.47f
        for (i in 0 until particles.n) {
            val rd = particles.rad[i]
            val fade = smooth((rd - 0.30f) / 0.15f) * smooth((1.35f - rd) / 0.35f)
            val a = fade * dust * 0.85f
            if (a <= 0.01f) continue
            val col = if (particles.hot[i]) Amber else Deep
            drawCircle(col.copy(alpha = a), particles.size[i] * (unit / 520f).coerceAtLeast(0.8f),
                Offset(c.x + cos(particles.ang[i]) * rd * field, c.y + sin(particles.ang[i]) * rd * field))
        }

        // 2. soft glow
        val glowR = r * 2.7f
        drawCircle(Brush.radialGradient(listOf(Amber.copy(alpha = (0.20f + 0.26f * amp) * dot), Color.Transparent), c, glowR), glowR, c)

        // 3. orbital arcs
        val stroke = Stroke(width = unit * 0.004f + 1f, cap = StrokeCap.Round)
        for (k in 0 until 3) {
            val rx = r * (1.42f + 0.16f * k)
            val ry = rx * 0.34f
            rotate(degrees = k * 58f + t * (7f + 4f * k), pivot = c) {
                drawArc(Amber.copy(alpha = (0.75f - 0.15f * k) * rings), startAngle = t * (36f + 14f * k), sweepAngle = 118f + 20f * k,
                    useCenter = false, topLeft = Offset(c.x - rx, c.y - ry), size = Size(rx * 2, ry * 2), style = stroke)
                drawArc(Deep.copy(alpha = 0.35f * rings), startAngle = t * (36f + 14f * k) + 180f, sweepAngle = 60f,
                    useCenter = false, topLeft = Offset(c.x - rx, c.y - ry), size = Size(rx * 2, ry * 2), style = stroke)
            }
        }

        // 4. wireframe sphere, front lines amber, back lines deep orange
        Holo3D.project(mesh, yaw = t * 0.45f, pitch = -0.35f + 0.10f * sin(t * 0.7f), roll = 0f, zoom = 1f, cx = c.x, cy = c.y, scale = r, out = proj)
        val lw = unit * 0.0028f + 0.8f
        for (i in 0 until mesh.edgeCount) {
            val a = mesh.ea[i]; val b = mesh.eb[i]
            val z = (proj.z[a] + proj.z[b]) / 2f
            val front = Holo3D.depthAlpha(z)
            drawLine(lerp(Deep, Amber, front).copy(alpha = front * 0.95f * wire), Offset(proj.x[a], proj.y[a]), Offset(proj.x[b], proj.y[b]), lw, StrokeCap.Round)
        }

        // 5. glowing core (this is the dot the boot animation grows from)
        val coreR = r * (0.13f + 0.14f * amp) * dot
        drawCircle(Brush.radialGradient(listOf(Hot, Amber.copy(alpha = 0.85f), Color.Transparent), c, coreR * 2.6f), coreR * 2.6f, c)
        drawCircle(Hot, coreR * 0.55f, c)

        // 6. press-and-hold progress
        if (hold > 0.01f) {
            val rr = r * 2.0f
            drawArc(Hot.copy(alpha = 0.9f), -90f, 360f * hold, false, Offset(c.x - rr, c.y - rr), Size(rr * 2, rr * 2),
                style = Stroke(width = unit * 0.008f + 1.5f, cap = StrokeCap.Round))
        }
    }
}
