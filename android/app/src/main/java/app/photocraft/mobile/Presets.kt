package app.photocraft.mobile

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

enum class PresetType(val title: String, val empty: String) {
    Filter("Filter-Vorlagen", "Stelle Filter ein und speichere sie hier."),
    Text("Text-Vorlagen", "Gestalte einen Text und speichere ihn hier, zum Beispiel als Wasserzeichen."),
    Logo("Logo-Vorlagen", "Füge ein Bild ein und speichere es hier, zum Beispiel als Wasserzeichen."),
}

/** Gespeicherte Einstellung. Größen und Abstände in [data] sind Anteile, damit sie auf jede Bildgröße passt. */
data class Preset(val id: String, val type: PresetType, val name: String, val data: JSONObject)

/** Vorlagen des Nutzers: `files/presets.json`, Logos als Kopie in `files/presets/`. */
object PresetStore {
    val all = mutableStateListOf<Preset>()
    private var loaded = false

    private fun file(context: Context) = File(context.filesDir, "presets.json")
    private fun logo(context: Context, name: String) = File(File(context.filesDir, "presets").apply { mkdirs() }, name)
    fun logoFile(context: Context, p: Preset) = logo(context, p.data.getString("file"))

    /** Neuer Platz für die Datei eines Logos. */
    fun newLogo(context: Context, original: String): File =
        logo(context, "${System.currentTimeMillis()}.${original.substringAfterLast('.', "png").filter { it.isLetterOrDigit() }.take(5).ifEmpty { "png" }}")

    fun load(context: Context) {
        if (loaded) return
        loaded = true
        val f = file(context)
        if (!f.exists()) return
        try {
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val type = PresetType.entries.firstOrNull { it.name == o.optString("type") } ?: continue
                all += Preset(o.getString("id"), type, o.getString("name"), o.getJSONObject("data"))
            }
        } catch (_: org.json.JSONException) {
            // Unlesbar: zur Seite legen, statt sie beim nächsten Speichern zu überschreiben.
            f.renameTo(File(context.filesDir, "presets-defekt-${System.currentTimeMillis()}.json"))
        }
    }

    private fun save(context: Context) {
        val arr = JSONArray()
        all.forEach { arr.put(JSONObject().put("id", it.id).put("type", it.type.name).put("name", it.name).put("data", it.data)) }
        // Erst daneben schreiben, dann tauschen: ein Abbruch lässt die alte Datei heil.
        val tmp = File(context.filesDir, "presets.json.tmp")
        tmp.writeText(arr.toString())
        check(tmp.renameTo(file(context))) { "Vorlage konnte nicht gespeichert werden" }
    }

    fun find(type: PresetType, name: String) = all.firstOrNull { it.type == type && it.name.equals(name.trim(), ignoreCase = true) }

    /** Speichern; eine Vorlage mit gleichem Namen wird ersetzt. */
    fun put(context: Context, type: PresetType, name: String, data: JSONObject) {
        val old = find(type, name)
        val new = Preset(old?.id ?: System.nanoTime().toString(), type, name.trim(), data)
        if (old == null) all += new else {
            all[all.indexOf(old)] = new
            dropLogo(context, old, new)
        }
        save(context)
    }

    fun rename(context: Context, p: Preset, name: String) {
        val i = all.indexOfFirst { it.id == p.id }
        if (i >= 0) all[i] = p.copy(name = name.trim())
        save(context)
    }

    fun delete(context: Context, p: Preset) {
        all.removeAll { it.id == p.id }
        save(context)
        dropLogo(context, p, null)
    }

    private fun dropLogo(context: Context, old: Preset, new: Preset?) {
        val name = old.data.optString("file")
        if (old.type == PresetType.Logo && name.isNotEmpty() && name != new?.data?.optString("file")) logo(context, name).delete()
    }
}

// ---------------------------------------------------------------- Filter

/** Baustein einer Filter-Vorlage, zum An- und Abwählen beim Speichern. */
class FilterPart(val label: String, val look: JSONObject? = null, val adjust: JSONObject? = null, val effect: JSONObject? = null)

/** Alles, was gerade am Bild eingestellt ist und sich als Vorlage merken lässt. */
fun filterParts(doc: DocInfo): List<FilterPart> = buildList {
    currentLook(doc)?.let { add(FilterPart("Look ${it.german}", look = JSONObject().put("id", it.id).put("opacity", lookLayer(doc)!!.opacity))) }
    recipe(doc).forEach { add(FilterPart(it.getString("kind"), effect = it)) }
    ADJUST_KINDS.mapNotNull { kind ->
        val l = adjustLayer(kind, doc)?.takeIf { it.visible } ?: return@mapNotNull null
        val params = JSONObject(l.adjust.toString()).apply { remove("kind") }
        doc.layers.indexOf(l) to FilterPart(adjustName(kind), adjust = JSONObject().put("kind", kind).put("params", params).put("opacity", l.opacity))
    }.sortedByDescending { it.first }.forEach { add(it.second) } // unterste Ebene zuerst
}

fun filterData(parts: List<FilterPart>): JSONObject = JSONObject()
    .put("adjust", JSONArray(parts.mapNotNull { it.adjust }))
    .put("effects", JSONArray(parts.mapNotNull { it.effect }))
    .apply { parts.firstNotNullOfOrNull { it.look }?.let { put("look", it) } }

private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }

val Preset.onlyEffects get() = !data.has("look") && data.optJSONArray("adjust").objects().isEmpty()

/** Effekte der Vorlage bei dieser Stärke (Prozent): der erste Regler jedes Effekts geht mit. */
private fun Preset.effects(strength: Float): List<JSONObject> = data.optJSONArray("effects").objects().map { e ->
    JSONObject(e.toString()).apply {
        val key = EFFECT_KINDS.firstOrNull { it.german == getString("kind") }?.sliders?.get(0)?.key ?: "s"
        val v = getJSONObject("values")
        if (v.has(key)) v.put(key, (v.getDouble(key) * strength * 0.1).roundToInt() / 10.0)
    }
}

/** Die Vorlage, die gerade am Bild hängt, und ihre Stärke. */
fun presetOf(doc: DocInfo): Pair<Preset, Int>? {
    val mark = doc.layers.firstNotNullOfOrNull { it.preset } ?: return null
    return PresetStore.all.firstOrNull { it.id == mark.id && it.type == PresetType.Filter }?.let { it to mark.strength }
}

/** Was von der angewendeten Vorlage noch unverändert da ist; selbst Nachgestelltes gehört nicht dazu. */
class UsedPreset(val effects: List<JSONObject>, val adjusts: List<LayerItem>)

fun usedPreset(doc: DocInfo): UsedPreset? {
    val (p, strength) = presetOf(doc) ?: return null
    val adjusts = p.data.optJSONArray("adjust").objects().mapNotNull { a ->
        adjustLayer(a.getString("kind"), doc)?.takeIf { l ->
            val want = a.getJSONObject("params")
            abs(l.opacity - a.getInt("opacity") * strength / 100f) <= 1f && want.keys().asSequence().all { k ->
                val x = want.opt(k)
                val y = l.adjust?.opt(k)
                if (x is Number && y is Number) abs(x.toDouble() - y.toDouble()) < 0.001 else x?.toString() == y?.toString()
            }
        }
    }
    return UsedPreset(p.effects(strength.toFloat()), adjusts)
}

/** Nimmt den Hinweis auf die Vorlage von den Ebenen. */
fun unmark(doc: DocInfo): Array<JSONObject> = doc.layers.filter { it.preset != null }.map {
    step("layer.setProps", JSONObject().put("layer", it.id).put("name", it.name + if (it.open) " " else ""))
}.toTypedArray()

/**
 * Vorlage mit [strength] Prozent: Effekte und Look wie in der Vorlage, Korrekturen gleicher Art werden ersetzt.
 * Hängt sie schon am Bild, ändert sich nur ihre Stärke; was danach dazukam, bleibt. Texte und Logos bleiben unberührt.
 */
fun filterSteps(p: Preset, doc: DocInfo, strength: Float = 100f): JSONArray = steps(*buildList {
    val same = presetOf(doc)?.first?.id == p.id
    val mark = PresetMark(p.id, strength.roundToInt())
    val adjusts = p.data.optJSONArray("adjust").objects()
    val kinds = adjusts.map { it.getString("kind") }
    // Korrekturen einer anderen Vorlage gehen mit ihr.
    val gone = if (same) emptyList() else usedPreset(doc)?.adjusts?.filter { it.adjust?.optString("kind") !in kinds } ?: emptyList()
    val look = p.data.optJSONObject("look")?.let { l -> LOOKS.firstOrNull { it.id == l.getString("id") }?.let { it to l.getInt("opacity") * strength / 100f } }
    // Den Hinweis trägt die Look-Ebene, sonst die erste Korrektur, sonst die Effektebene.
    val onFx = look == null && adjusts.isEmpty()
    addAll(unmark(doc))
    gone.forEach { add(step("layer.delete", JSONObject().put("layer", it.id))) }
    val keep = if (same && look?.first == currentLook(doc)) lookLayer(doc) else null
    if (keep == null) deleteLook(doc)?.let { add(it) }

    val mine = p.effects(strength)
    val want = if (same) recipe(doc).filter { e -> mine.none { it.getString("kind") == e.getString("kind") } } + mine else mine
    val fx = fxLayer(doc)
    if (fx != null && sameRecipe(recipe(doc), want)) {
        if (onFx) add(step("layer.setProps", JSONObject().put("layer", fx.id).put("name", fx.name + mark + if (fx.open) " " else "")))
        add(selectBase(doc))
    } else addAll(fxSteps(doc, want, mark.takeIf { onFx }))

    adjusts.forEachIndexed { i, a ->
        val kind = a.getString("kind")
        val old = adjustLayer(kind, doc)
        fun params() = JSONObject().apply { if (old != null) put("layer", old.id) }
        if (old == null) add(newAdjust(kind))
        val values = a.getJSONObject("params")
        // Beim Schieben der Stärke bleibt selbst Nachgestelltes (etwa Kontrast neben Helligkeit) stehen.
        if (values.length() > 0 && !(same && old != null)) add(step("layer.setAdjustment", params().apply { values.keys().forEach { put(it, values.get(it)) } }))
        val props = params().put("opacity", a.getInt("opacity") * strength / 10000.0).put("visible", true)
        if (look == null && i == 0) props.put("name", (old?.name ?: adjustName(kind)) + mark)
        add(step("layer.setProps", props))
    }
    if (look != null) {
        if (keep != null) add(step("layer.setProps", JSONObject().put("layer", keep.id).put("opacity", look.second / 100.0).put("name", keep.name + mark)))
        else {
            topAdjust(doc, gone)?.let { add(step("layer.select", JSONObject().put("layer", it.id))) }
            addAll(newLook(look.first, look.second, mark))
        }
    }
    restoreActive(if (doc.active in gone) doc.copy(layers = doc.layers.map { it.copy(active = it == photoLayer(doc)) }) else doc)?.let { add(it) }
}.toTypedArray())

// ---------------------------------------------------------------- Text und Logo

private fun DocInfo.side() = min(width, height).toFloat()

/** Lage zur nächsten Kante (oder zur Mitte), damit ein Wasserzeichen auf jedem Bild in seiner Ecke sitzt. */
private fun anchor(lo: Float, hi: Float, len: Float, side: Float): JSONArray {
    val mid = (lo + hi) / 2f
    val (at, d) = when {
        mid < len * 0.4f -> "start" to lo
        mid > len * 0.6f -> "end" to len - hi
        else -> "center" to mid - len / 2f
    }
    return JSONArray().put(at).put((d / side).toDouble())
}

private fun placeData(l: LayerItem, doc: DocInfo): JSONObject {
    val b = l.bounds ?: error("Die Ebene ist leer.")
    return JSONObject().put("rotate", l.angle.toDouble())
        .put("x", anchor(b.left, b.right, doc.width.toFloat(), doc.side()))
        .put("y", anchor(b.top, b.bottom, doc.height.toFloat(), doc.side()))
}

private val FX_KINDS = listOf("stroke", "dropShadow", "outerGlow")
private val FX_LENGTHS = arrayOf("size", "distance")

fun textData(l: LayerItem, doc: DocInfo): JSONObject {
    val t = l.text ?: error("Das ist kein Text.")
    val em = t.getDouble("size") * t.getDouble("scale")
    val fx = JSONObject()
    for (kind in FX_KINDS) {
        val e = l.fx?.optJSONObject(kind) ?: continue
        fx.put(kind, JSONObject(e.toString()).apply { FX_LENGTHS.forEach { if (has(it)) put(it, getDouble(it) / em) } })
    }
    return JSONObject().put("style", t).put("size", em / doc.side()).put("opacity", l.opacity).put("fx", fx).put("place", placeData(l, doc))
}

/** Neues kommt immer ganz nach oben, über Filter und Effekte. */
fun selectTop(doc: DocInfo) = doc.layers.firstOrNull()?.let { step("layer.select", JSONObject().put("layer", it.id)) }

fun textSteps(p: Preset, doc: DocInfo): JSONArray {
    val t = p.data.getJSONObject("style")
    val em = p.data.getDouble("size") * doc.side()
    val create = JSONObject().put("x", doc.width / 2).put("y", doc.height / 2).put("text", t.getString("text")).put("align", "center")
        .put("size", em * 72.0 / doc.resolution).put("color", t.getString("color")).put("font", t.getString("font"))
        .put("fauxBold", t.optBoolean("bold")).put("fauxItalic", t.optBoolean("italic"))
        .put("underline", t.optBoolean("underline")).put("strikethrough", t.optBoolean("strike"))
    val fx = FX_KINDS.mapNotNull { kind ->
        val e = p.data.getJSONObject("fx").optJSONObject(kind) ?: return@mapNotNull null
        val params = JSONObject(e.toString()).apply { FX_LENGTHS.forEach { if (has(it)) put(it, getDouble(it) * em) } }
        when (kind) {
            "stroke" -> params.put("position", "outside")
            "dropShadow" -> params.put("useGlobalLight", false)
            else -> params.put("blend", "normal").put("technique", "softer")
        }
        step("layer.layerStyle.$kind", params).put("fit", JSONArray(FX_LENGTHS.toList()))
    }
    return steps(
        selectTop(doc), step("type.create", create), step("app.place", p.data.getJSONObject("place")), *fx.toTypedArray(),
        step("layer.setProps", JSONObject().put("opacity", p.data.getInt("opacity") / 100.0)),
    )
}

/** Die eigene Datei des Logos wird mitgespeichert, es bleibt also auch dann, wenn das Bild aus der Galerie verschwindet. Blockiert. */
fun logoData(context: Context, l: LayerItem, doc: DocInfo): JSONObject {
    val b = l.bounds ?: error("Die Ebene ist leer.")
    val tmp = File(context.cacheDir, "logo.tmp")
    val name = JSONObject(NativeEngine.query("app.exportEmbedded", JSONObject().put("layer", l.id).put("path", tmp.absolutePath).toString())).getString("name")
    val file = PresetStore.newLogo(context, name)
    tmp.copyTo(file)
    return JSONObject().put("file", file.name).put("opacity", l.opacity).put("blend", l.blend)
        .put("place", placeData(l, doc).put("width", (b.width / doc.side()).toDouble()))
}

fun logoSteps(context: Context, p: Preset, doc: DocInfo): JSONArray = steps(
    selectTop(doc),
    step("file.placeEmbedded", JSONObject().put("path", PresetStore.logoFile(context, p).absolutePath).put("smartObject", true)),
    step("app.place", p.data.getJSONObject("place")),
    step("layer.setProps", JSONObject().put("name", p.name).put("opacity", p.data.getInt("opacity") / 100.0).put("blend", p.data.getString("blend"))),
)

// ---------------------------------------------------------------- Oberfläche

/** Gespeicherte Vorlagen einer Art: antippen = anwenden, lange drücken = umbenennen oder löschen. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PresetPanel(type: PresetType, selected: String?, enabled: Boolean, canSave: Boolean, onSave: () -> Unit, onPick: (Preset) -> Unit, onEdit: (Preset) -> Unit, onDone: () -> Unit) {
    val list = PresetStore.all.filter { it.type == type }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(type.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            TextButton(onClick = onDone) { Text("Fertig") }
        }
        @Composable
        fun Card(on: Boolean, active: Boolean, onClick: () -> Unit, onLong: (() -> Unit)?, content: @Composable () -> Unit) = Surface(
            shape = MaterialTheme.shapes.medium,
            color = if (on) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
            border = if (on) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
            modifier = Modifier.clip(MaterialTheme.shapes.medium).combinedClickable(enabled = active, onLongClick = onLong, onClick = onClick),
        ) { Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 12.dp), Arrangement.Center, Alignment.CenterVertically) { content() } }

        // Wächst bis zur vierten Reihe (angeschnitten, damit man sieht, dass es weitergeht), danach senkrecht scrollen.
        LazyVerticalGrid(
            GridCells.Fixed(2), Modifier.fillMaxWidth().heightIn(max = 196.dp).padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Card(false, canSave && enabled, onSave, null) {
                    val c = MaterialTheme.colorScheme.primary.copy(alpha = if (canSave) 1f else 0.4f)
                    Icon(Icons.Outlined.Add, null, Modifier.size(20.dp), tint = c)
                    Text("Speichern", Modifier.padding(start = 6.dp), color = c, fontWeight = FontWeight.Medium)
                }
            }
            items(list, key = { it.id }) { p ->
                Card(p.id == selected, enabled, { onPick(p) }, { onEdit(p) }) { Text(p.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
        Text(
            if (list.isEmpty()) type.empty else "Antippen: anwenden · lange drücken: umbenennen oder löschen",
            Modifier.padding(bottom = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Name für eine neue Vorlage; bei Filtern lässt sich wählen, was hineinkommt. */
@Composable
fun SavePresetDialog(type: PresetType, suggestion: String, parts: List<FilterPart>, onDismiss: () -> Unit, onSave: (String, List<FilterPart>) -> Unit) {
    var name by remember { mutableStateOf(suggestion) }
    var off by remember { mutableStateOf(setOf<Int>()) }
    val chosen = parts.filterIndexed { i, _ -> i !in off }
    val exists = PresetStore.find(type, name) != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Als Vorlage speichern") },
        text = {
            Column {
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true)
                if (type != PresetType.Filter) Text(
                    "Gemerkt werden auch Größe, Drehung und Platz im Bild.", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
                parts.forEachIndexed { i, p ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(i !in off, { on -> off = if (on) off - i else off + i })
                        Text(p.label)
                    }
                }
                if (exists) Text("Die Vorlage mit diesem Namen wird ersetzt.", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(name, chosen) }, enabled = name.isNotBlank() && (type != PresetType.Filter || chosen.isNotEmpty())) { Text(if (exists) "Ersetzen" else "Speichern") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } },
    )
}

@Composable
fun EditPresetDialog(p: Preset, onDismiss: () -> Unit, onRename: (String) -> Unit, onDelete: () -> Unit) {
    var name by remember { mutableStateOf(p.name) }
    val taken = PresetStore.find(p.type, name)?.let { it.id != p.id } == true
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Vorlage bearbeiten") },
        text = {
            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true, isError = taken,
                supportingText = if (taken) { { Text("Diesen Namen gibt es schon.") } } else null)
        },
        confirmButton = { TextButton(onClick = { onRename(name) }, enabled = name.isNotBlank() && !taken) { Text("OK") } },
        dismissButton = {
            Row {
                TextButton(onClick = onDelete) { Text("Löschen", color = MaterialTheme.colorScheme.error) }
                TextButton(onClick = onDismiss) { Text("Abbrechen") }
            }
        },
    )
}
