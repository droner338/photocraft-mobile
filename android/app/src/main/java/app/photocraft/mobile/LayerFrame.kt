package app.photocraft.mobile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONArray
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/** Um [deg] Grad gedreht (im Uhrzeigersinn, y zeigt nach unten). */
fun Offset.turned(deg: Float): Offset {
    val r = Math.toRadians(deg.toDouble())
    val (s, c) = sin(r).toFloat() to cos(r).toFloat()
    return Offset(x * c - y * s, x * s + y * c)
}

/** Lage einer Ebene: ein um [angle] Grad gedrehtes Rechteck. */
data class LayerBox(val center: Offset, val w: Float, val h: Float, val angle: Float) {
    fun contains(p: Offset, margin: Float = 0f): Boolean {
        val d = (p - center).turned(-angle)
        return abs(d.x) <= w / 2 + margin && abs(d.y) <= h / 2 + margin
    }

    /** Punkt am Rechteck: ([u], [v]) von -1 (links, oben) bis 1 (rechts, unten). */
    fun at(u: Float, v: Float) = center + Offset(u * w / 2, v * h / 2).turned(angle)
}

/** Was am Rahmen angefasst wird. */
enum class Grip(val u: Float, val v: Float) { Delete(-1f, -1f), Edit(1f, -1f), Scale(1f, 1f), Left(-1f, 0f), Right(1f, 0f) }

/** Eine laufende Geste auf einer Ebene. Der Renderer bewegt die Ebene mit, gerechnet wird erst am Ende. */
class LayerMove(val id: Long, private val start: LayerBox, val grip: Grip?) {
    val key = "drag-${System.nanoTime()}"
    val ended = CompletableDeferred<Unit>()

    private var shift = Offset.Zero
    private var turn = 0f
    private var zoom = 1f
    private var stretch = 0f

    /** Die Ebene liegt beim Renderer bereit; null = noch nicht bekannt, false = geht nicht, dann Vorschau über die Engine. */
    var lifted: Boolean? = null

    /** Aktuelle Lage; [alignX]/[alignY]: Hilfslinien durch die Mitte (senkrecht, waagerecht). */
    var box by mutableStateOf(start)
        private set
    var alignX by mutableStateOf(false)
        private set
    var alignY by mutableStateOf(false)
        private set

    val moved get() = box != start
    val growth get() = box.h / start.h

    fun drag(by: Offset) { shift += by }
    fun rotate(deg: Float) { turn += deg }
    fun scale(k: Float) { zoom = (zoom * k).coerceIn(0.02f, 50f) }

    /** Seitlicher Punkt um [by] gezogen: nur die Breite ändert sich, die andere Seite bleibt stehen. */
    fun widen(by: Offset) { stretch += by.turned(-start.angle).x * (grip?.u ?: 0f) }

    /**
     * Rechnet die Lage aus; nahe an [guides] (Mitten anderer Ebenen und des Bildes) oder an der Geraden rastet sie ein.
     * [near] = Fangweite in Bildpunkten. Ergebnis: gerade neu eingerastet.
     */
    fun update(guides: List<Offset>, near: Float): Boolean {
        val w = max(start.w * 0.1f, start.w * zoom + stretch)
        var angle = start.angle + turn
        val right = (angle / 90f).roundToInt() * 90f
        val straight = turn != 0f && abs(angle - right) < 3f
        if (straight) angle = right
        var c = start.center + shift
        var x: Float? = null
        var y: Float? = null
        if (shift != Offset.Zero) {
            x = guides.map { it.x }.filter { abs(it - c.x) < near }.minByOrNull { abs(it - c.x) }
            y = guides.map { it.y }.filter { abs(it - c.y) < near }.minByOrNull { abs(it - c.y) }
            c = Offset(x ?: c.x, y ?: c.y)
        }
        // Nur verschoben: ganze Bildpunkte, damit nichts unscharf wird.
        if (turn == 0f && zoom == 1f && stretch == 0f) c = start.center + Offset((c.x - start.center.x).roundToInt().toFloat(), (c.y - start.center.y).roundToInt().toFloat())
        c += Offset((w - start.w * zoom) / 2 * (grip?.u ?: 0f), 0f).turned(start.angle)
        val (ax, ay) = (straight || x != null) to (straight || y != null)
        val click = (ax && !alignX) || (ay && !alignY)
        box = LayerBox(c, w, start.h * zoom, angle)
        alignX = ax
        alignY = ay
        return click
    }

    /** Abbildung von der alten auf die neue Lage: x' = a·x + c·y + e, y' = b·x + d·y + f. */
    fun matrix(): FloatArray {
        fun lin(p: Offset): Offset = p.turned(-start.angle).let { Offset(it.x * box.w / start.w, it.y * box.h / start.h) }.turned(box.angle)
        val (x, y) = lin(Offset(1f, 0f)) to lin(Offset(0f, 1f))
        val e = box.center - lin(start.center)
        return floatArrayOf(x.x, x.y, y.x, y.y, e.x, e.y)
    }

    fun matrixJson() = JSONArray().apply { matrix().forEach { put(it.toDouble()) } }
}

/** Rahmen auf dem Bildschirm: mit Abstand zum Inhalt und groß genug, dass sich die Knöpfe nicht überdecken. */
fun Density.frameOf(onScreen: LayerBox): LayerBox {
    val pad = 10.dp.toPx() * 2
    return onScreen.copy(w = max(onScreen.w + pad, 76.dp.toPx()), h = max(onScreen.h + pad, 52.dp.toPx()))
}

/** Stelle eines Knopfs; ragt der Rahmen aus der Ansicht [area], bleibt er trotzdem erreichbar. */
private fun Density.gripPos(frame: LayerBox, g: Grip, area: Size): Offset {
    val m = 16.dp.toPx()
    val p = frame.at(g.u, g.v)
    return Offset(p.x.coerceIn(m, max(m, area.width - m)), p.y.coerceIn(m, max(m, area.height - m)))
}

private fun gripsOf(text: Boolean) = Grip.entries.filter { text || it != Grip.Edit }

/** Der Knopf unter dem Finger. [text]: die Ebene hat auch den Stift zum Bearbeiten. */
fun Density.gripAt(p: Offset, frame: LayerBox, text: Boolean, area: Size): Grip? =
    gripsOf(text).map { it to (gripPos(frame, it, area) - p).getDistance() }.filter { it.second < 24.dp.toPx() }.minByOrNull { it.second }?.first

private val DELETE = Color(0xFFE94B3C)
private val GUIDE = Color(0xFF2FD6B0)
private val INK = Color(0xFF1A1A1A)

/** Zeichnet Rahmen und Knöpfe. [pencil] = Stift-Symbol; null: ohne Bearbeiten-Knopf. */
fun DrawScope.drawLayerFrame(frame: LayerBox, pencil: Painter?) {
    val line = Path().apply {
        listOf(frame.at(-1f, -1f), frame.at(1f, -1f), frame.at(1f, 1f), frame.at(-1f, 1f)).forEachIndexed { i, p -> if (i == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y) }
        close()
    }
    // Dünner Schatten, damit die weiße Linie auch auf hellen Bildern zu sehen ist.
    drawPath(line, Color(0x59000000), style = Stroke(3.dp.toPx(), join = StrokeJoin.Round))
    drawPath(line, Color.White, style = Stroke(1.5.dp.toPx(), join = StrokeJoin.Round))
    for (g in gripsOf(pencil != null)) {
        val c = gripPos(frame, g, size)
        val r = (if (g == Grip.Left || g == Grip.Right) 7.5.dp else 13.dp).toPx()
        drawCircle(Color(0x33000000), r + 1.5.dp.toPx(), c + Offset(0f, 1.dp.toPx()))
        drawCircle(if (g == Grip.Delete) DELETE else Color.White, r, c)
        val a = 4.5.dp.toPx()
        when (g) {
            Grip.Delete -> for (k in listOf(-1f, 1f)) drawLine(Color.White, c + Offset(-a, -a * k), c + Offset(a, a * k), 3.dp.toPx(), StrokeCap.Round)
            Grip.Edit -> pencil?.let { p ->
                val s = 16.dp.toPx()
                translate(c.x - s / 2, c.y - s / 2) { with(p) { draw(Size(s, s), colorFilter = ColorFilter.tint(INK)) } }
            }
            Grip.Scale -> {
                val b = 6.dp.toPx()
                val w = 2.dp.toPx()
                fun arm(x: Float, y: Float) = c + Offset(x, y).turned(frame.angle)
                drawLine(INK, arm(-b, -b), arm(b, b), w, StrokeCap.Round)
                for (k in listOf(-1f, 1f)) {
                    drawLine(INK, arm(k * b, k * b), arm(k * (b - a), k * b), w, StrokeCap.Round)
                    drawLine(INK, arm(k * b, k * b), arm(k * b, k * (b - a)), w, StrokeCap.Round)
                }
            }
            else -> {}
        }
    }
}

/** Gestrichelte Hilfslinien durch die Mitte [c]: senkrecht und/oder waagerecht ausgerichtet. */
fun DrawScope.drawGuides(c: Offset, vertical: Boolean, horizontal: Boolean) {
    val l = 34.dp.toPx()
    val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))
    if (vertical) drawLine(GUIDE, c - Offset(0f, l), c + Offset(0f, l), 1.5.dp.toPx(), pathEffect = dash)
    if (horizontal) drawLine(GUIDE, c - Offset(l, 0f), c + Offset(l, 0f), 1.5.dp.toPx(), pathEffect = dash)
}
