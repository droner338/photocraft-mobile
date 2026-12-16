package app.photocraft.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

data class LayerItem(
    val id: Long,
    val name: String,
    val kind: String,
    val depth: Int,
    val visible: Boolean,
    val opacity: Int,
    val blend: String,
    val active: Boolean,
    val hasMask: Boolean = false,
    /** Werte einer Korrekturebene (`kind` + Parameter), sonst null. */
    val adjust: JSONObject? = null,
    /** Textebene: Text, Größe, Schrift, Farbe, Stil; sonst null. */
    val text: JSONObject? = null,
    /** Eingeschaltete Effekte (stroke, dropShadow, outerGlow). */
    val fx: JSONObject? = null,
    /** Lage im Bild (nur Text und eingefügte Bilder). */
    val bounds: Rect? = null,
    /** Dieselbe Lage, aber mit der Ebene gedreht. */
    val box: LayerBox? = null,
    /** Drehung in Grad (nur Text und eingefügte Bilder). */
    val angle: Float = 0f,
    /** Diese Ebene gehört zur Filter-Vorlage [PresetMark.id]. */
    val preset: PresetMark? = null,
    /** Effektebene, deren Effekte im vollen Bild noch nicht gerechnet sind (siehe `stage.rs`). */
    val open: Boolean = false,
) {
    /** Name für die Anzeige, ohne das Rezept der Effektebene. */
    val title get() = if (name.startsWith(FX_LAYER)) "Effekte" else name
}

/**
 * Vorlage und ihre Stärke in Prozent. Steht unsichtbar hinter dem Namen einer Ebene, die von ihr kommt:
 * So stimmt sie auch nach Rückgängig, Wiederholen und Wiederherstellen.
 */
data class PresetMark(val id: String, val strength: Int) {
    override fun toString() = "$SEPARATOR$id$SEPARATOR$strength"

    companion object {
        const val SEPARATOR = '\u2063'
        fun of(parts: List<String>): PresetMark? = if (parts.size == 3) parts[2].toIntOrNull()?.let { PresetMark(parts[1], it) } else null
    }
}

data class DocInfo(
    val width: Int = 0,
    val height: Int = 0,
    val resolution: Float = 72f,
    val layers: List<LayerItem> = emptyList(),
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val renderMs: Long = 0,
    /** So viele Schritte lassen sich rückgängig machen. */
    val past: Int = 0,
) {
    val active: LayerItem? get() = layers.firstOrNull { it.active }

    companion object {
        fun parse(json: String): DocInfo {
            val o = JSONObject(json)
            val arr = o.optJSONArray("layers") ?: JSONArray()
            val layers = (0 until arr.length()).map { i ->
                val l = arr.getJSONObject(i)
                val raw = l.getString("name")
                val open = raw.startsWith(FX_LAYER) && raw.endsWith(" ")
                val parts = (if (open) raw.trimEnd() else raw).split(PresetMark.SEPARATOR)
                LayerItem(
                    id = l.getLong("id"),
                    name = parts[0],
                    preset = PresetMark.of(parts),
                    open = open,
                    kind = l.getString("kind"),
                    depth = l.getInt("depth"),
                    visible = l.getBoolean("visible"),
                    opacity = l.getInt("opacity"),
                    blend = l.getString("blend"),
                    active = l.getBoolean("active"),
                    hasMask = l.optBoolean("hasMask"),
                    adjust = l.optJSONObject("adjust"),
                    text = l.optJSONObject("text"),
                    fx = l.optJSONObject("fx"),
                    angle = l.optDouble("angle", 0.0).toFloat(),
                    bounds = l.optJSONArray("bounds")?.let { b ->
                        fun at(i: Int) = b.getDouble(i).toFloat()
                        Rect(at(0), at(1), at(2), at(3))
                    },
                    box = l.optJSONArray("box")?.let { b ->
                        fun at(i: Int) = b.getDouble(i).toFloat()
                        LayerBox(Offset(at(0), at(1)), at(2).coerceAtLeast(1f), at(3).coerceAtLeast(1f), l.optDouble("angle", 0.0).toFloat())
                    },
                )
            }
            return DocInfo(o.optInt("width"), o.optInt("height"), o.optDouble("resolution", 72.0).toFloat(), layers, o.optBoolean("canUndo"), o.optBoolean("canRedo"), o.optLong("renderMs"), o.optInt("past"))
        }
    }
}

/** Füllmethoden der Engine (Schlüssel → englischer Name), einmal geladen. */
object BlendModes {
    val all: List<Pair<String, String>> by lazy {
        val arr = JSONArray(NativeEngine.blendModes())
        (0 until arr.length()).map { arr.getJSONArray(it).let { p -> p.getString(0) to p.getString(1) } }
    }

    fun german(key: String): String {
        val label = all.firstOrNull { it.first == key }?.second ?: key
        return GERMAN[label] ?: label
    }

    private val GERMAN = mapOf(
        "Pass Through" to "Hindurchwirken",
        "Normal" to "Normal",
        "Dissolve" to "Sprenkeln",
        "Darken" to "Abdunkeln",
        "Multiply" to "Multiplizieren",
        "Color Burn" to "Farbig nachbelichten",
        "Linear Burn" to "Linear nachbelichten",
        "Darker Color" to "Dunklere Farbe",
        "Lighten" to "Aufhellen",
        "Screen" to "Negativ multiplizieren",
        "Color Dodge" to "Farbig abwedeln",
        "Linear Dodge (Add)" to "Linear abwedeln (Add.)",
        "Lighter Color" to "Hellere Farbe",
        "Overlay" to "Ineinanderkopieren",
        "Soft Light" to "Weiches Licht",
        "Hard Light" to "Hartes Licht",
        "Vivid Light" to "Strahlendes Licht",
        "Linear Light" to "Lineares Licht",
        "Pin Light" to "Lichtpunkt",
        "Hard Mix" to "Hart mischen",
        "Difference" to "Differenz",
        "Exclusion" to "Ausschluss",
        "Subtract" to "Subtrahieren",
        "Divide" to "Dividieren",
        "Hue" to "Farbton",
        "Saturation" to "Sättigung",
        "Color" to "Farbe",
        "Luminosity" to "Luminanz",
    )
}

private fun kindGerman(kind: String) = when (kind) {
    "Pixel" -> "Pixel"
    "Group" -> "Gruppe"
    "Adjustment" -> "Einstellung"
    "Fill" -> "Füllung"
    "Type" -> "Text"
    "Shape" -> "Form"
    "Smart Object" -> "Smartobjekt"
    else -> kind
}

/** Ebenenliste mit Sichtbarkeit, Deckkraft, Füllmethode und Anordnen. [run] schickt einen Engine-Befehl. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LayersSheet(doc: DocInfo, onDismiss: () -> Unit, run: (id: String, params: String) -> Unit) {
    // Ganz geöffnet, sonst schneidet die Systemleiste Deckkraft und Füllmethode ab.
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).navigationBarsPadding()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Ebenen", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = { run("layer.new.layer", "{}") }) { Text("+ Neu") }
                TextButton(onClick = { run("layer.arrange.bringForward", "{}") }, enabled = doc.active != null) { Text("▲") }
                TextButton(onClick = { run("layer.arrange.sendBackward", "{}") }, enabled = doc.active != null) { Text("▼") }
                TextButton(onClick = { run("layer.delete", "{}") }, enabled = doc.active != null && doc.layers.size > 1) { Text("Löschen") }
            }
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
                items(doc.layers, key = { it.id }) { l ->
                    LayerRow(l, onSelect = { run("layer.select", """{"layer":${l.id}}""") }, onVisible = { v ->
                        run("layer.setProps", """{"layer":${l.id},"visible":$v}""")
                    })
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            doc.active?.let { ActiveLayerControls(it, run) }
        }
    }
}

@Composable
private fun LayerRow(l: LayerItem, onSelect: () -> Unit, onVisible: (Boolean) -> Unit) {
    val bg = if (l.active) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface
    Row(
        Modifier.fillMaxWidth().background(bg, MaterialTheme.shapes.small).clickable(onClick = onSelect).padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = l.visible, onCheckedChange = onVisible)
        Box(Modifier.width((l.depth * 16).dp))
        Column(Modifier.weight(1f)) {
            Text(l.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "${kindGerman(l.kind)}${if (l.hasMask) " + Maske" else ""} · ${l.opacity} % · ${BlendModes.german(l.blend)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ActiveLayerControls(l: LayerItem, run: (String, String) -> Unit) {
    // Der Regler zeigt den Wert sofort; die Engine bekommt ihn beim Loslassen (ein Rückgängig-Schritt).
    var opacity by remember(l.id, l.opacity) { mutableFloatStateOf(l.opacity.toFloat()) }
    var menu by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(bottom = 16.dp)) {
        Text("„${l.title}“", style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Deckkraft", Modifier.width(112.dp))
            Slider(
                value = opacity,
                onValueChange = { opacity = it },
                onValueChangeFinished = { run("layer.setProps", """{"layer":${l.id},"opacity":${opacity / 100f}}""") },
                valueRange = 0f..100f,
                modifier = Modifier.weight(1f),
            )
            Text("${opacity.toInt()} %", Modifier.width(52.dp))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Füllmethode", Modifier.width(112.dp))
            Box(Modifier.weight(1f)) {
                OutlinedButton(onClick = { menu = true }, modifier = Modifier.fillMaxWidth()) { Text(BlendModes.german(l.blend)) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    val modes = if (l.kind == "Group") BlendModes.all else BlendModes.all.filter { it.second != "Pass Through" }
                    modes.forEach { (key, _) ->
                        DropdownMenuItem(text = { Text(BlendModes.german(key)) }, onClick = {
                            menu = false
                            run("layer.setProps", """{"layer":${l.id},"blend":"$key"}""")
                        })
                    }
                }
            }
        }
    }
}
