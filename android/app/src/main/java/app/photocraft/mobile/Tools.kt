package app.photocraft.mobile

import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Icon
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** Farben für Pinsel und Text. */
val SWATCHES = listOf(
    0xFF000000, 0xFFFFFFFF, 0xFF808080, 0xFFE53935, 0xFFFF9800, 0xFFFFEB3B,
    0xFF43A047, 0xFF00ACC1, 0xFF1E88E5, 0xFF8E24AA, 0xFFEC407A, 0xFF795548,
).map { Color(it) }

fun Color.hex(): String {
    fun c(v: Float) = (v * 255).roundToInt().coerceIn(0, 255).toString(16).padStart(2, '0')
    return "#${c(red)}${c(green)}${c(blue)}"
}

/** Farbauswahl; mit [onNone] steht „aus“ vorn. Der bunte Kreis öffnet den freien Farbwähler. */
@Composable
fun ColorRow(selected: Color?, onNone: (() -> Unit)? = null, onPick: (Color) -> Unit) {
    var picker by remember { mutableStateOf(false) }
    val primary = MaterialTheme.colorScheme.primary
    fun ring(on: Boolean) = Modifier.size(34.dp).border(if (on) 3.dp else 1.dp, if (on) primary else Color(0x33000000), CircleShape).padding(if (on) 5.dp else 3.dp).clip(CircleShape)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (onNone != null) {
            Box(ring(selected == null).clickable(onClick = onNone), contentAlignment = Alignment.Center) { Icon(Icons.Outlined.Block, "Aus", Modifier.size(22.dp)) }
        }
        Box(
            ring(selected != null && selected !in SWATCHES)
                .background(Brush.sweepGradient(listOf(Color.Red, Color.Yellow, Color.Green, Color.Cyan, Color.Blue, Color.Magenta, Color.Red)))
                .semantics { contentDescription = "Eigene Farbe" }.clickable { picker = true },
        )
        SWATCHES.forEach { c -> Box(ring(c == selected).background(c).clickable { onPick(c) }) }
    }
    if (picker) ColorPicker(selected ?: Color.Red, onDismiss = { picker = false }) { picker = false; onPick(it) }
}

/** Freier Farbwähler: Feld für Sättigung und Helligkeit, darunter der Farbton. */
@Composable
private fun ColorPicker(initial: Color, onDismiss: () -> Unit, onOk: (Color) -> Unit) {
    val start = remember { FloatArray(3).also { android.graphics.Color.colorToHSV(initial.toArgb(), it) } }
    var h by remember { mutableFloatStateOf(start[0]) }
    var s by remember { mutableFloatStateOf(start[1]) }
    var v by remember { mutableFloatStateOf(start[2]) }
    fun Modifier.drag(on: (x: Float, y: Float) -> Unit) = pointerInput(Unit) {
        awaitEachGesture {
            var c = awaitFirstDown()
            while (c.pressed) {
                on((c.position.x / size.width).coerceIn(0f, 1f), (c.position.y / size.height).coerceIn(0f, 1f))
                c.consume()
                c = awaitPointerEvent().changes.firstOrNull { it.id == c.id } ?: break
            }
        }
    }
    val color = Color.hsv(h.coerceIn(0f, 360f), s, v)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Farbe") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Canvas(Modifier.fillMaxWidth().height(200.dp).drag { x, y -> s = x; v = 1f - y }) {
                    drawRect(Brush.horizontalGradient(listOf(Color.White, Color.hsv(h, 1f, 1f))))
                    drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
                    val at = Offset(s * size.width, (1f - v) * size.height)
                    drawCircle(Color.Black, 12.dp.toPx(), at, style = Stroke(1.dp.toPx()))
                    drawCircle(Color.White, 10.dp.toPx(), at, style = Stroke(3.dp.toPx()))
                }
                Canvas(Modifier.fillMaxWidth().height(32.dp).drag { x, _ -> h = (x * 360f).coerceAtMost(359.9f) }) {
                    drawRect(Brush.horizontalGradient((0..6).map { Color.hsv(it * 60f % 360f, 1f, 1f) }))
                    val x = h / 360f * size.width
                    drawLine(Color.White, Offset(x, 0f), Offset(x, size.height), 5.dp.toPx())
                    drawLine(Color.Black, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                }
                Box(Modifier.fillMaxWidth().height(36.dp).background(color, MaterialTheme.shapes.small).border(1.dp, Color(0x33000000), MaterialTheme.shapes.small))
            }
        },
        confirmButton = { TextButton(onClick = { onOk(Color(color.toArgb())) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } },
    )
}

/** Beschrifteter Regler; [onDone] beim Loslassen (ein Rückgängig-Schritt pro Bewegung). */
@Composable
fun LabeledSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    format: (Float) -> String = { it.roundToInt().toString() },
    onChange: (Float) -> Unit = {},
    onDone: (Float) -> Unit,
) {
    var v by remember(value) { mutableFloatStateOf(value) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(104.dp), style = MaterialTheme.typography.bodyMedium)
        Slider(
            value = v,
            onValueChange = { v = it; onChange(it) },
            onValueChangeFinished = { onDone(v) },
            valueRange = range,
            modifier = Modifier.weight(1f),
        )
        Text(format(v), Modifier.width(56.dp), style = MaterialTheme.typography.bodySmall)
    }
}

// ---------------------------------------------------------------- Bild: Drehen, Spiegeln, Größe

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImageSheet(doc: DocInfo, onDismiss: () -> Unit, onCrop: () -> Unit, run: (String, String) -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).navigationBarsPadding().padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Bild · ${doc.width}×${doc.height} px", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onDismiss(); onCrop() }, Modifier.weight(1f)) { Text("Freistellen …") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { run("image.imageRotation.90ccw", "{}") }, Modifier.weight(1f)) { Text("⟲ 90°") }
                OutlinedButton(onClick = { run("image.imageRotation.90cw", "{}") }, Modifier.weight(1f)) { Text("⟳ 90°") }
                OutlinedButton(onClick = { run("image.imageRotation.180", "{}") }, Modifier.weight(1f)) { Text("180°") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { run("image.imageRotation.flipCanvasHorizontal", "{}") }, Modifier.weight(1f)) { Text("↔ Spiegeln") }
                OutlinedButton(onClick = { run("image.imageRotation.flipCanvasVertical", "{}") }, Modifier.weight(1f)) { Text("↕ Spiegeln") }
            }
            HorizontalDivider()
            var angle by remember { mutableFloatStateOf(0f) }
            LabeledSlider("Gerade richten", 0f, -45f..45f, { "%.1f°".format(it) }, onChange = { angle = it }) { angle = it }
            TextButton(onClick = { if (angle != 0f) run("image.rotation.arbitrary", """{"angle":$angle}""") }, enabled = angle != 0f) {
                Text("Um ${"%.1f".format(angle)}° drehen")
            }
            HorizontalDivider()
            var pct by remember { mutableFloatStateOf(100f) }
            val nw = (doc.width * pct / 100f).roundToInt().coerceAtLeast(1)
            val nh = (doc.height * pct / 100f).roundToInt().coerceAtLeast(1)
            LabeledSlider("Größe", 100f, 10f..100f, { "${it.roundToInt()} %" }, onChange = { pct = it }) { pct = it }
            TextButton(onClick = { run("image.imageSize", """{"width":$nw,"height":$nh}""") }, enabled = pct < 99.5f) {
                Text("Auf $nw×$nh px verkleinern")
            }
        }
    }
}

// ---------------------------------------------------------------- Filter (Korrekturebenen und Bildfilter)

data class AdjustSlider(val key: String, val german: String, val range: ClosedFloatingPointRange<Float>, val decimals: Int = 0, val default: Float = 0f)

/** Eintrag im Filter-Tab: [kind] = Korrekturebene (jederzeit änderbar), sonst Bildfilter zur Auswahl ([effects]). */
data class FilterItem(
    val german: String,
    val icon: ImageVector,
    val kind: String? = null,
    val sliders: List<AdjustSlider> = emptyList(),
    val effects: List<EffectKind> = emptyList(),
)

/** Regler für die Deckkraft der Korrekturebene statt für einen ihrer Werte: 0 = Farbe, 100 = ganz schwarzweiß. */
private const val STRENGTH_KEY = "strength"

val FILTER_ITEMS = listOf(
    FilterItem("Blur", Icons.Outlined.BlurOn, effects = BLUR_KINDS),
    FilterItem("Helligkeit", Icons.Outlined.LightMode, "brightnessContrast", listOf(
        AdjustSlider("brightness", "Helligkeit", -150f..150f), AdjustSlider("contrast", "Kontrast", -50f..100f))),
    FilterItem("Farbe", Icons.Outlined.Palette, "hueSaturation", listOf(
        AdjustSlider("hue", "Farbton", -180f..180f), AdjustSlider("saturation", "Sättigung", -100f..100f),
        AdjustSlider("lightness", "Helligkeit", -100f..100f))),
    FilterItem("Wärme", Icons.Outlined.Thermostat, "vibrance", listOf(
        AdjustSlider("temperature", "Temperatur", -100f..100f), AdjustSlider("tint", "Tönung", -100f..100f),
        AdjustSlider("vibrance", "Dynamik", -100f..100f), AdjustSlider("saturation", "Sättigung", -100f..100f))),
    FilterItem("Belichtung", Icons.Outlined.Exposure, "exposure", listOf(
        AdjustSlider("exposure", "Belichtung", -5f..5f, 2), AdjustSlider("offset", "Versatz", -0.5f..0.5f, 3),
        AdjustSlider("gamma", "Gamma", 0.1f..3f, 2, 1f))),
    FilterItem("Schwarzweiß", Icons.Outlined.FilterBAndW, "blackWhite", listOf(
        AdjustSlider(STRENGTH_KEY, "Stärke", 0f..100f))),
    FilterItem("Körnung", Icons.Outlined.Grain, effects = GRAIN_KINDS),
)

private fun num(v: Float, decimals: Int) = if (decimals == 0) v.roundToInt().toString() else "%.${decimals}f".format(java.util.Locale.ROOT, v)

/** Korrekturebene dieser Art: die aktive, sonst die oberste. */
private fun adjustLayer(item: FilterItem, doc: DocInfo): LayerItem? {
    fun LayerItem.fits() = adjust?.optString("kind") == item.kind
    return doc.active?.takeIf { it.fits() } ?: doc.layers.firstOrNull { it.fits() }
}

/** Setzt [key] auf der Korrekturebene; legt sie vorher an, wenn es sie noch nicht gibt. */
private fun adjustSteps(item: FilterItem, doc: DocInfo, key: String, value: String): JSONArray {
    val layer = adjustLayer(item, doc)
    val params = JSONObject().apply { if (layer != null) put("layer", layer.id) }
    return steps(
        if (layer == null) step("layer.newAdjustmentLayer.${item.kind}", JSONObject().put("name", item.german)) else null,
        if (key == STRENGTH_KEY) step("layer.setProps", params.put("opacity", value.toDouble() / 100.0))
        else step("layer.setAdjustment", params.put(key, value.toDouble())),
    )
}

/** Regler für eine Farbkorrektur, unten im Editor statt eines Fensters. Wirkt schon beim Schieben. */
@Composable
fun FilterPanel(item: FilterItem, doc: DocInfo, run: (String, String) -> Unit, live: LiveEdit, onDone: () -> Unit) {
    val layer = adjustLayer(item, doc)
    val now by rememberUpdatedState(doc)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(item.german, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            if (layer != null) TextButton(onClick = { run("layer.delete", """{"layer":${layer.id}}""") }) { Text("Entfernen") }
            TextButton(onClick = onDone) { Text("Fertig") }
        }
        item.sliders.forEach { s ->
            val v = when {
                layer == null -> s.default
                s.key == STRENGTH_KEY -> layer.opacity.toFloat()
                else -> layer.adjust?.optDouble(s.key, s.default.toDouble())?.toFloat() ?: s.default
            }
            LabeledSlider(s.german, v, s.range, { num(it, s.decimals) }, onChange = { nv -> live.preview { adjustSteps(item, now, s.key, num(nv, s.decimals)) } }) { nv ->
                live.commit({ adjustSteps(item, now, s.key, num(nv, s.decimals)) })
            }
        }
    }
}

// ---------------------------------------------------------------- Pinsel

enum class PaintTarget { Layer, Mask }

class BrushState {
    var eraser by mutableStateOf(false)
    var target by mutableStateOf(PaintTarget.Layer)
    var size by mutableFloatStateOf(40f)
    var opacity by mutableFloatStateOf(1f)
    var hardness by mutableFloatStateOf(0.8f)
    var color by mutableStateOf(Color.Black)

    /** Parameter für `paint.stroke` (ohne Punkte). Auf der Maske: Pinsel = verbergen (schwarz), Radierer = aufdecken (weiß). */
    fun params(): String {
        val common = """"size":$size,"opacity":$opacity,"hardness":$hardness"""
        return when {
            target == PaintTarget.Mask -> """$common,"target":"mask","color":"${if (eraser) "#ffffff" else "#000000"}""""
            eraser -> """$common,"erase":true"""
            else -> """$common,"color":"${color.hex()}""""
        }
    }
}

@Composable
fun PaintPanel(brush: BrushState, doc: DocInfo, maxSize: Float, run: (String, String) -> Unit, onDone: () -> Unit) {
    val active = doc.active
    var more by remember { mutableStateOf(false) }
    val mask = brush.target == PaintTarget.Mask
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer, MaterialTheme.shapes.medium).padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = !brush.eraser, onClick = { brush.eraser = false }, label = { Text(if (mask) "Verbergen" else "Pinsel") })
            FilterChip(selected = brush.eraser, onClick = { brush.eraser = true }, label = { Text(if (mask) "Aufdecken" else "Radierer") })
            Text("·")
            FilterChip(selected = !mask, onClick = { brush.target = PaintTarget.Layer }, label = { Text("Ebene") })
            if (active?.hasMask == true) {
                FilterChip(selected = mask, onClick = { brush.target = PaintTarget.Mask }, label = { Text("Maske") })
            } else if (active != null) {
                TextButton(onClick = { run("layer.layerMask.revealAll", """{"layer":${active.id}}"""); brush.target = PaintTarget.Mask }) { Text("+ Maske") }
            }
        }
        LabeledSlider("Größe", brush.size, 1f..maxSize, { "${it.roundToInt()} px" }, onChange = { brush.size = it }) { brush.size = it }
        if (more) {
            LabeledSlider("Deckkraft", brush.opacity * 100f, 1f..100f, { "${it.roundToInt()} %" }, onChange = { brush.opacity = it / 100f }) { brush.opacity = it / 100f }
            LabeledSlider("Härte", brush.hardness * 100f, 0f..100f, { "${it.roundToInt()} %" }, onChange = { brush.hardness = it / 100f }) { brush.hardness = it / 100f }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                if (!mask && !brush.eraser) ColorRow(brush.color) { brush.color = it }
                else Text(active?.name ?: "", maxLines = 1, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { more = !more }) { Text(if (more) "Weniger" else "Mehr") }
            TextButton(onClick = onDone) { Text("Fertig") }
        }
    }
}
