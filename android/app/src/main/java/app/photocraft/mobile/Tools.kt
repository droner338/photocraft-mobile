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

@Composable
fun ColorRow(selected: Color, onPick: (Color) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        SWATCHES.forEach { c ->
            val ring = if (c == selected) MaterialTheme.colorScheme.primary else Color(0x33000000)
            Box(
                Modifier.size(34.dp).border(if (c == selected) 3.dp else 1.dp, ring, CircleShape).padding(3.dp)
                    .background(c, CircleShape).clickable { onPick(c) },
            )
        }
    }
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

data class AdjustSlider(val key: String, val german: String, val range: ClosedFloatingPointRange<Float>, val decimals: Int = 0)

/** Eintrag im Filter-Tab: [kind] = Korrekturebene (jederzeit änderbar), sonst Bildfilter [filter] auf die aktive Ebene. */
data class FilterItem(
    val german: String,
    val icon: ImageVector,
    val kind: String? = null,
    val sliders: List<AdjustSlider> = emptyList(),
    val filter: String? = null,
)

val FILTER_ITEMS = listOf(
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
        AdjustSlider("gamma", "Gamma", 0.1f..3f, 2))),
    FilterItem("Schwarzweiß", Icons.Outlined.FilterBAndW, "blackWhite"),
    FilterItem("Weich", Icons.Outlined.BlurOn, filter = "filter.blur.gaussianBlur", sliders = listOf(AdjustSlider("radius", "Radius", 0.5f..40f, 1))),
    FilterItem("Körnung", Icons.Outlined.Grain, filter = "filter.noise.addNoise", sliders = listOf(AdjustSlider("amount", "Stärke", 1f..40f))),
)

private fun num(v: Float, decimals: Int) = if (decimals == 0) v.roundToInt().toString() else "%.${decimals}f".format(java.util.Locale.ROOT, v)

/** Regler für einen Filter-Eintrag, unten im Editor statt eines Fensters. */
@Composable
fun FilterPanel(item: FilterItem, doc: DocInfo, run: (String, String) -> Unit, onAdjust: (item: FilterItem, layer: Long?, key: String, value: String) -> Unit, onDone: () -> Unit) {
    // Korrekturebene dieser Art: die aktive, sonst die oberste.
    val layer = item.kind?.let { k -> doc.active?.takeIf { it.adjust?.optString("kind") == k } ?: doc.layers.firstOrNull { it.adjust?.optString("kind") == k } }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(item.german, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            if (layer != null) TextButton(onClick = { run("layer.delete", """{"layer":${layer.id}}""") }) { Text("Entfernen") }
            TextButton(onClick = onDone) { Text("Fertig") }
        }
        if (item.kind != null) {
            if (item.sliders.isEmpty()) {
                Text(
                    if (layer != null) "Ist aktiv. „Entfernen“ nimmt es wieder weg." else "Tippe auf „Anwenden“.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (layer == null) TextButton(onClick = { run("layer.newAdjustmentLayer.${item.kind}", """{"name":"${item.german}"}""") }) { Text("Anwenden") }
            }
            item.sliders.forEach { s ->
                val v = layer?.adjust?.optDouble(s.key, 0.0)?.toFloat() ?: 0f
                LabeledSlider(s.german, v, s.range, { num(it, s.decimals) }) { nv -> onAdjust(item, layer?.id, s.key, num(nv, s.decimals)) }
            }
        } else {
            var values by remember(item) { mutableStateOf(item.sliders.associate { it.key to (it.range.start + it.range.endInclusive) / 6f }) }
            item.sliders.forEach { s ->
                LabeledSlider(s.german, values[s.key]!!, s.range, { num(it, s.decimals) }, onChange = { values = values + (s.key to it) }) { values = values + (s.key to it) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Wirkt auf: ${doc.active?.name ?: "–"}", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                TextButton(onClick = {
                    val extra = if (item.filter == "filter.noise.addNoise") ""","monochromatic":true""" else ""
                    run(item.filter!!, values.entries.joinToString(",", "{", "$extra}") { (k, v) -> "\"$k\":${num(v, 2)}" })
                }) { Text("Anwenden") }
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

// ---------------------------------------------------------------- Text

/** Ergebnis des Text-Dialogs. [font] null = Standardschrift. */
data class TextSpec(
    val text: String, val sizePx: Float, val color: Color, val font: String?, val opacity: Float,
    val bold: Boolean = false, val italic: Boolean = false, val underline: Boolean = false, val strike: Boolean = false,
)

/** Eingabe für neuen oder geänderten Text. Größe in Bildpixeln. */
@Composable
fun TextDialog(
    title: String,
    initial: TextSpec,
    maxSize: Float,
    onDismiss: () -> Unit,
    onOk: (TextSpec) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf(initial.text) }
    var size by remember { mutableFloatStateOf(initial.sizePx) }
    var color by remember { mutableStateOf(initial.color) }
    var font by remember { mutableStateOf(initial.font) }
    var opacity by remember { mutableFloatStateOf(initial.opacity * 100f) }
    var bold by remember { mutableStateOf(initial.bold) }
    var italic by remember { mutableStateOf(initial.italic) }
    var underline by remember { mutableStateOf(initial.underline) }
    var strike by remember { mutableStateOf(initial.strike) }
    var families by remember { mutableStateOf<List<FontChoice>>(emptyList()) }
    var menu by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { families = withContext(Dispatchers.Default) { FontStore.families(context) } }

    val pickFont = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        note = "Lade Schrift …"
        scope.launch {
            note = try {
                val name = withContext(Dispatchers.IO) {
                    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "schrift.ttf"
                }
                val names = withContext(Dispatchers.IO) { FontStore.import(context, uri, name) }
                families = withContext(Dispatchers.Default) { FontStore.families(context) }
                font = names.first()
                "„${names.first()}“ geladen"
            } catch (t: Throwable) {
                "Fehler: ${t.message ?: t}"
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val tf = families.firstOrNull { it.name == font }?.typeface
                OutlinedTextField(
                    value = text, onValueChange = { text = it }, label = { Text("Text") }, modifier = Modifier.fillMaxWidth(),
                    textStyle = LocalTextStyle.current.copy(
                        fontFamily = tf?.let { FontFamily(it) },
                        fontWeight = if (bold) FontWeight.Bold else null,
                        fontStyle = if (italic) FontStyle.Italic else null,
                        textDecoration = TextDecoration.combine(listOfNotNull(TextDecoration.Underline.takeIf { underline }, TextDecoration.LineThrough.takeIf { strike })),
                    ),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Schrift", Modifier.width(104.dp), style = MaterialTheme.typography.bodyMedium)
                    Box(Modifier.weight(1f)) {
                        OutlinedButton(onClick = { menu = true }, modifier = Modifier.fillMaxWidth()) {
                            Text(font ?: "Standard", maxLines = 1, fontFamily = tf?.let { FontFamily(it) })
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, modifier = Modifier.heightIn(max = 360.dp)) {
                            DropdownMenuItem(text = { Text("+ Schrift laden (TTF, OTF, ZIP) …") }, onClick = {
                                menu = false
                                pickFont.launch(arrayOf("*/*"))
                            })
                            DropdownMenuItem(text = { Text("Standard") }, onClick = { menu = false; font = null })
                            families.forEach { f ->
                                DropdownMenuItem(
                                    text = { Text(if (f.custom) "★ ${f.name}" else f.name, fontFamily = f.typeface?.let { FontFamily(it) }) },
                                    onClick = { menu = false; font = f.name },
                                )
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    @Composable
                    fun StyleChip(on: Boolean, label: String, desc: String, style: androidx.compose.ui.text.TextStyle, toggle: () -> Unit) =
                        FilterChip(selected = on, onClick = toggle, label = { Text(label, style = style) }, modifier = Modifier.semantics { contentDescription = desc })
                    StyleChip(bold, "F", "Fett", LocalTextStyle.current.copy(fontWeight = FontWeight.Bold)) { bold = !bold }
                    StyleChip(italic, "K", "Kursiv", LocalTextStyle.current.copy(fontStyle = FontStyle.Italic)) { italic = !italic }
                    StyleChip(underline, "U", "Unterstrichen", LocalTextStyle.current.copy(textDecoration = TextDecoration.Underline)) { underline = !underline }
                    StyleChip(strike, "S", "Durchgestrichen", LocalTextStyle.current.copy(textDecoration = TextDecoration.LineThrough)) { strike = !strike }
                }
                if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LabeledSlider("Größe", size, 8f..maxSize, { "${it.roundToInt()} px" }, onChange = { size = it }) { size = it }
                LabeledSlider("Deckkraft", opacity, 1f..100f, { "${it.roundToInt()} %" }, onChange = { opacity = it }) { opacity = it }
                ColorRow(color) { color = it }
            }
        },
        confirmButton = { TextButton(onClick = { onOk(TextSpec(text, size, color, font, opacity / 100f, bold, italic, underline, strike)) }, enabled = text.isNotBlank()) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } },
    )
}
