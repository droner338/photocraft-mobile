package app.photocraft.mobile

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyHorizontalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

fun parseColor(hex: String?): Color? = runCatching { Color(android.graphics.Color.parseColor(hex)) }.getOrNull()

/** Aussehen für den nächsten neuen Text. [font] null = Standardschrift. */
data class TextLook(
    val color: Color = Color.White, val font: String? = null,
    val bold: Boolean = false, val italic: Boolean = false, val underline: Boolean = false, val strike: Boolean = false,
)

/** Werte einer Textebene aus dem Engine-Zustand. Größen in Bildpunkten, so wie sie im Bild erscheinen. */
class TextValues(layer: LayerItem, private val resolution: Float) {
    val id = layer.id
    private val t = layer.text ?: JSONObject()
    private val fx = layer.fx
    val text: String = t.optString("text")
    private val scale = t.optDouble("scale", 1.0).toFloat().takeIf { it > 0.001f } ?: 1f
    val size = t.optDouble("size", 48.0).toFloat() * scale
    val opacity = layer.opacity.toFloat()
    val look = TextLook(parseColor(t.optString("color")) ?: Color.White, t.optString("font").ifBlank { null },
        t.optBoolean("bold"), t.optBoolean("italic"), t.optBoolean("underline"), t.optBoolean("strike"))
    val stroke: JSONObject? = fx?.optJSONObject("stroke")
    val shadow: JSONObject? = fx?.optJSONObject("dropShadow")
    val glow: JSONObject? = fx?.optJSONObject("outerGlow")

    /** Schritt, der den Zeichenstil des ganzen Textes ändert; nur die genannten Werte. */
    fun style(vararg p: Pair<String, Any>): JSONObject {
        val run = JSONObject().put("start", 0).put("end", text.codePointCount(0, text.length))
        p.forEach { (k, v) -> run.put(k, v) }
        return step("type.edit", JSONObject().put("layer", id).put("runs", JSONArray().put(run)))
    }

    fun sizeStep(px: Float) = style("size" to (px / scale * 72f / resolution).toDouble())

    fun opacityStep(percent: Float) = step("layer.setProps", JSONObject().put("layer", id).put("opacity", (percent / 100f).toDouble()))

    private fun effect(kind: String, vararg p: Pair<String, Any>) =
        step("layer.layerStyle.$kind", JSONObject().put("layer", id).apply { p.forEach { (k, v) -> put(k, if (v is Float) v.toDouble() else v) } }, "size", "distance")

    fun off(kind: String) = effect(kind, "enabled" to false)

    // Regler 0–100 bezogen auf die Schriftgröße, damit die Effekte bei jedem Text gleich wirken.
    private fun px(percent: Float, share: Float) = (size * share * percent / 100f).coerceIn(0f, 250f)
    private fun percent(o: JSONObject?, share: Float, default: Float) =
        o?.let { (it.optDouble("size").toFloat() / (size * share) * 100f).coerceIn(0f, 100f) } ?: default

    val strokeColor get() = stroke?.let { parseColor(it.optString("color")) }
    val strokeWidth get() = percent(stroke, 0.25f, 25f)
    fun strokeStep(color: Color, width: Float) =
        effect("stroke", "color" to color.hex(), "size" to px(width, 0.25f).coerceAtLeast(1f), "position" to "outside", "opacity" to 100f)

    val shadowColor get() = shadow?.let { parseColor(it.optString("color")) }
    private val shadowAngle get() = Math.toRadians(shadow?.optDouble("angle") ?: 135.0).toFloat()
    private val shadowDist get() = shadow?.let { it.optDouble("distance").toFloat() / size * 100f } ?: 11.3f
    val shadowX get() = -cos(shadowAngle) * shadowDist
    val shadowY get() = sin(shadowAngle) * shadowDist
    val shadowBlur get() = percent(shadow, 0.5f, 15f)
    val shadowOpacity get() = shadow?.optDouble("opacity")?.toFloat() ?: 70f

    /** [x], [y] in Prozent der Schriftgröße; positiv = nach rechts bzw. unten. */
    fun shadowStep(color: Color, x: Float, y: Float, blur: Float, opacity: Float) = effect(
        "dropShadow", "color" to color.hex(), "angle" to Math.toDegrees(atan2(y, -x).toDouble()), "distance" to size * hypot(x, y) / 100f,
        "useGlobalLight" to false, "spread" to 0f, "size" to px(blur, 0.5f), "opacity" to opacity)

    val glowColor get() = glow?.let { parseColor(it.optString("color")) }
    val glowSize get() = percent(glow, 0.6f, 40f)
    val glowNeon get() = (glow?.optDouble("spread") ?: 0.0) > 15.0
    fun glowStep(color: Color, size: Float, neon: Boolean) = effect(
        "outerGlow", "color" to color.hex(), "size" to px(size, 0.6f).coerceAtLeast(1f), "spread" to if (neon) 35f else 5f,
        "opacity" to 90f, "blend" to "normal", "technique" to "softer")
}

private enum class TextTab(val label: String) { Text("TEXT"), Font("SCHRIFT"), Stroke("RAND"), Shadow("SCHATTEN"), Glow("LEUCHTEN"), Opacity("DECKKRAFT") }

/** Bedienfeld für die gewählte Textebene. Änderungen sind beim Schieben schon im Bild zu sehen. */
@Composable
fun TextPanel(layer: LayerItem, doc: DocInfo, live: LiveEdit, onLook: (TextLook) -> Unit, onEdit: () -> Unit, onDone: () -> Unit) {
    var tab by remember { mutableStateOf(TextTab.Text) }
    val v = remember(layer, doc.resolution) { TextValues(layer, doc.resolution) }
    // Schritte werden erst gebaut, wenn sie dran sind: dann zählen die Werte von diesem Moment.
    val now by rememberUpdatedState(v)
    fun show(s: TextValues.() -> JSONObject) = live.preview { steps(now.s()) }
    fun take(s: TextValues.() -> JSONObject) = live.commit({ steps(now.s()) })

    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                TextTab.entries.forEach { t ->
                    val used = when (t) {
                        TextTab.Stroke -> v.stroke != null
                        TextTab.Shadow -> v.shadow != null
                        TextTab.Glow -> v.glow != null
                        TextTab.Opacity -> v.opacity < 99.5f
                        else -> false
                    }
                    Column(
                        Modifier.clip(MaterialTheme.shapes.small).clickable { tab = t }.padding(horizontal = 9.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            t.label, fontSize = 13.sp, fontWeight = if (t == tab) FontWeight.Bold else FontWeight.Medium,
                            color = if (t == tab) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Box(Modifier.padding(top = 2.dp).size(5.dp).background(if (used) MaterialTheme.colorScheme.primary else Color.Transparent, CircleShape))
                    }
                }
            }
            IconButton(onClick = onDone) { Icon(Icons.Outlined.Check, "Fertig", tint = MaterialTheme.colorScheme.primary) }
        }
        // Feste Höhe, damit das Bild beim Wechseln möglichst nicht springt.
        Column(
            Modifier.fillMaxWidth().height(if (tab == TextTab.Shadow) 236.dp else 148.dp).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            when (tab) {
                TextTab.Text -> {
                    ColorRow(v.look.color) { c -> onLook(v.look.copy(color = c)); take { style("color" to c.hex()) } }
                    val largest = (maxOf(doc.width, doc.height) / 2f).coerceAtLeast(64f)
                    LabeledSlider("Größe", v.size.coerceIn(8f, largest), 8f..largest, { "${it.roundToInt()} px" }, onChange = { s -> show { sizeStep(s) } }) { s -> take { sizeStep(s) } }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onEdit) { Icon(Icons.Outlined.Keyboard, "Text ändern") }
                        @Composable
                        fun StyleChip(on: Boolean, label: String, desc: String, key: String, style: TextStyle, look: TextLook) =
                            FilterChip(selected = on, onClick = { onLook(look); take { style(key to !on) } }, label = { Text(label, style = style) }, modifier = Modifier.semantics { contentDescription = desc })
                        val base = LocalTextStyle.current
                        val l = v.look
                        StyleChip(l.bold, "F", "Fett", "fauxBold", base.copy(fontWeight = FontWeight.Bold), l.copy(bold = !l.bold))
                        StyleChip(l.italic, "K", "Kursiv", "fauxItalic", base.copy(fontStyle = FontStyle.Italic), l.copy(italic = !l.italic))
                        StyleChip(l.underline, "U", "Unterstrichen", "underline", base.copy(textDecoration = TextDecoration.Underline), l.copy(underline = !l.underline))
                        StyleChip(l.strike, "S", "Durchgestrichen", "strikethrough", base.copy(textDecoration = TextDecoration.LineThrough), l.copy(strike = !l.strike))
                    }
                }
                TextTab.Font -> FontGrid(v.look.font) { f -> onLook(v.look.copy(font = f)); take { style("font" to f) } }
                TextTab.Stroke -> {
                    ColorRow(v.strokeColor, onNone = { if (v.stroke != null) take { off("stroke") } }) { c -> take { strokeStep(c, strokeWidth) } }
                    fun c() = now.strokeColor ?: Color.Black
                    LabeledSlider("Stärke", v.strokeWidth, 0f..100f, onChange = { s -> show { strokeStep(c(), s) } }) { s -> take { strokeStep(c(), s) } }
                }
                TextTab.Shadow -> {
                    ColorRow(v.shadowColor, onNone = { if (v.shadow != null) take { off("dropShadow") } }) { c -> take { shadowStep(c, shadowX, shadowY, shadowBlur, shadowOpacity) } }
                    @Composable
                    fun Part(label: String, value: Float, range: ClosedFloatingPointRange<Float>, build: TextValues.(Color, Float) -> JSONObject) =
                        LabeledSlider(label, value, range, onChange = { s -> show { build(shadowColor ?: Color.Black, s) } }) { s -> take { build(shadowColor ?: Color.Black, s) } }
                    Part("X", v.shadowX, -50f..50f) { c, s -> shadowStep(c, s, shadowY, shadowBlur, shadowOpacity) }
                    Part("Y", v.shadowY, -50f..50f) { c, s -> shadowStep(c, shadowX, s, shadowBlur, shadowOpacity) }
                    Part("Unschärfe", v.shadowBlur, 0f..100f) { c, s -> shadowStep(c, shadowX, shadowY, s, shadowOpacity) }
                    Part("Deckkraft", v.shadowOpacity, 0f..100f) { c, s -> shadowStep(c, shadowX, shadowY, shadowBlur, s) }
                }
                TextTab.Glow -> {
                    ColorRow(v.glowColor, onNone = { if (v.glow != null) take { off("outerGlow") } }) { c -> take { glowStep(c, glowSize, glowNeon) } }
                    fun c() = now.glowColor ?: Color(0xFFEC407A)
                    LabeledSlider("Stärke", v.glowSize, 0f..100f, onChange = { s -> show { glowStep(c(), s, glowNeon) } }) { s -> take { glowStep(c(), s, glowNeon) } }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = v.glow != null && !v.glowNeon, onClick = { take { glowStep(c(), glowSize, false) } }, label = { Text("Weich") })
                        FilterChip(selected = v.glow != null && v.glowNeon, onClick = { take { glowStep(c(), glowSize, true) } }, label = { Text("Neon") })
                    }
                }
                TextTab.Opacity ->
                    LabeledSlider("Deckkraft", v.opacity.coerceAtLeast(1f), 1f..100f, { "${it.roundToInt()} %" }, onChange = { o -> show { opacityStep(o) } }) { o -> take { opacityStep(o) } }
            }
        }
    }
}

/** Schriftauswahl, eigene Schriften in sich selbst gezeigt; die erste Karte lädt neue. */
@Composable
private fun FontGrid(current: String?, onPick: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var families by remember { mutableStateOf<List<FontChoice>>(emptyList()) }
    var note by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { families = withContext(Dispatchers.Default) { FontStore.families(context) } }
    val pickFont = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        note = "Lade Schrift …"
        scope.launch {
            note = try {
                val names = withContext(Dispatchers.IO) {
                    val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "schrift.ttf"
                    FontStore.import(context, uri, name)
                }
                families = withContext(Dispatchers.Default) { FontStore.families(context) }
                onPick(names.first())
                ""
            } catch (t: Throwable) {
                "Fehler: ${t.message ?: t}"
            }
        }
    }
    @Composable
    fun FontCard(label: String, on: Boolean, family: FontFamily?, onClick: () -> Unit) {
        val color = if (on) MaterialTheme.colorScheme.primary else Color.Transparent
        Box(
            Modifier.fillMaxSize().clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surfaceContainer)
                .border(2.dp, color, MaterialTheme.shapes.medium).clickable(onClick = onClick).padding(horizontal = 14.dp),
            contentAlignment = Alignment.Center,
        ) { Text(label, Modifier.widthIn(max = 180.dp), maxLines = 1, fontFamily = family, fontSize = 17.sp) }
    }
    if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    LazyHorizontalGrid(
        rows = GridCells.Fixed(2), modifier = Modifier.fillMaxWidth().height(116.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item { FontCard("+ Schrift laden", false, null) { pickFont.launch(arrayOf("*/*")) } }
        items(families) { f -> FontCard(f.name, f.name == current, f.typeface?.let { FontFamily(it) }) { onPick(f.name) } }
    }
}

/** Nur die Texteingabe; alles andere stellt das Bedienfeld ein. */
@Composable
fun TextInputDialog(title: String, initial: String, onDismiss: () -> Unit, onOk: (String) -> Unit) {
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(initial.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value, { value = it }, Modifier.fillMaxWidth().focusRequester(focus), maxLines = 5) },
        confirmButton = { TextButton(onClick = { onOk(value.text) }, enabled = value.text.isNotBlank()) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } },
    )
}
