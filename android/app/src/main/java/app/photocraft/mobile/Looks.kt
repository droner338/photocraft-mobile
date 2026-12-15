package app.photocraft.mobile

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/** So beginnt der Name der Look-Ebene. */
const val LOOK_LAYER = "Look: "

/** Fertiger Look: Farbtabelle [id] aus der Engine-Brücke (`looks.rs`), dazu passende Effekte. */
class Look(val id: String, val german: String, vararg fx: Pair<String, Float>) {
    val recipe = fx.map { (name, v) -> recipeEntry(name, mapOf(EFFECT_KINDS.first { it.german == name }.sliders[0].key to v)) }
    val effects = fx.joinToString(" · ") { it.first }
}

val LOOKS = listOf(
    Look("rose", "Rosé"),
    Look("erdbeere", "Erdbeere", "Soft Blur" to 25f),
    Look("wolke", "Wolke", "Glow" to 15f),
    Look("klar", "Klar"),
    Look("schnee", "Schnee", "Glow" to 12f),
    Look("eisblau", "Eisblau", "Soft Blur" to 55f, "Glow" to 12f, "Körnung" to 12f),
    Look("puder", "Puder", "Soft Blur" to 35f),
    Look("sand", "Sand"),
    Look("honig", "Honig"),
    Look("automat", "Automat", "Körnung" to 12f),
    Look("film35", "Film 35", "Vignette" to 20f, "Körnung" to 22f),
    Look("kino", "Kino"),
    Look("daemmerung", "Dämmerung", "Vignette" to 25f, "Körnung" to 12f),
    Look("mono", "Mono", "Körnung" to 18f),
)

fun lookLayer(doc: DocInfo): LayerItem? = doc.layers.firstOrNull { it.kind == "Adjustment" && it.name.startsWith(LOOK_LAYER) }
fun currentLook(doc: DocInfo): Look? = lookLayer(doc)?.let { l -> LOOKS.firstOrNull { it.german == l.name.removePrefix(LOOK_LAYER) } }

/** Oberste Korrektur, die direkt auf Foto und Effekten liegt: darüber kommt der Look. */
fun topAdjust(doc: DocInfo, gone: List<LayerItem> = emptyList()): LayerItem? {
    val base = doc.layers.indexOf(fxLayer(doc) ?: photoLayer(doc) ?: return null)
    return doc.layers.take(base.coerceAtLeast(0)).takeLastWhile { it.adjust != null }.firstOrNull { it != lookLayer(doc) && it !in gone }
}

/** Look-Ebene über der gewählten Ebene. */
fun newLook(look: Look, opacity: Float, mark: PresetMark? = null) = arrayOf(
    step("app.look", JSONObject().put("look", look.id).put("name", LOOK_LAYER + look.german + (mark ?: ""))),
    step("layer.setProps", JSONObject().put("opacity", opacity / 100.0)),
)

fun deleteLook(doc: DocInfo) = lookLayer(doc)?.let { step("layer.delete", JSONObject().put("layer", it.id)) }

/**
 * Wechselt den Look (null = ohne). Seine passenden Effekte kommen mit und gehen mit dem nächsten Look wieder;
 * selbst eingestellte Effekte bleiben, wie sie sind. Ebenso geht eine Vorlage mit allem, was von ihr kommt.
 */
fun lookSteps(doc: DocInfo, look: Look?): JSONArray {
    val now = recipe(doc)
    val used = usedPreset(doc)
    val brought = used?.effects ?: currentLook(doc)?.recipe ?: emptyList()
    val gone = used?.adjusts ?: emptyList()
    val own = now.filter { e -> brought.none { sameRecipe(listOf(it), listOf(e)) } }
    val want = own + (look?.recipe ?: emptyList()).filter { e -> own.none { it.getString("kind") == e.getString("kind") } }
    return steps(
        *unmark(doc),
        deleteLook(doc),
        *gone.map { step("layer.delete", JSONObject().put("layer", it.id)) }.toTypedArray(),
        *(if (sameRecipe(now, want)) listOf(selectBase(doc)) else fxSteps(doc, want)).toTypedArray(),
        topAdjust(doc, gone)?.let { step("layer.select", JSONObject().put("layer", it.id)) },
        *(if (look == null) emptyArray() else newLook(look, 100f)),
        restoreActive(if (doc.active in gone) doc.copy(layers = doc.layers.map { it.copy(active = it == photoLayer(doc)) }) else doc),
    )
}

/** Mit dem Herz markierte Looks und Vorlagen; sie stehen vorn. */
object Favorites {
    var ids by mutableStateOf(setOf<String>())
        private set

    private fun prefs(context: Context) = context.getSharedPreferences("favoriten", Context.MODE_PRIVATE)
    fun load(context: Context) { ids = prefs(context).getStringSet("ids", null)?.toSet() ?: emptySet() }
    fun toggle(context: Context, id: String) {
        ids = if (id in ids) ids - id else ids + id
        prefs(context).edit().putStringSet("ids", ids).apply()
    }
}

/** Kleines Bild vom Ergebnis der Schritte. Blockiert. */
fun thumbnail(steps: JSONArray): ImageBitmap {
    val d = NativeEngine.thumb(steps.toString(), 300)
    return Bitmap.createBitmap(d, 2, d[0], d[0], d[1], Bitmap.Config.ARGB_8888).asImageBitmap()
}

// ---------------------------------------------------------------- Oberfläche

private val CARD = RoundedCornerShape(10.dp)

/** Looks und eigene Vorlagen als Raster, darunter das Lineal für die Stärke des Looks oder der Vorlage. */
@Composable
fun FilterPanel(
    doc: DocInfo, live: LiveEdit, thumbs: Map<String, ImageBitmap>, enabled: Boolean,
    onLook: (Look?) -> Unit, onPreset: (Preset) -> Unit, onEdit: (Preset) -> Unit, onSave: () -> Unit, onFavorite: (String) -> Unit,
) {
    val look = currentLook(doc)
    val preset = presetOf(doc)
    val strength = preset?.second ?: lookLayer(doc)?.opacity ?: 0
    val presets = PresetStore.all.filter { it.type == PresetType.Filter }
    val canSave = filterParts(doc).isNotEmpty()
    val now by rememberUpdatedState(doc)
    // Während des Schiebens zeigt die Kachel den Wert unter dem Finger.
    var sliding by remember { mutableStateOf<Int?>(null) }
    Column(Modifier.fillMaxWidth()) {
        LazyVerticalGrid(
            GridCells.Fixed(4), Modifier.fillMaxWidth().height(172.dp).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "original") { LookCard("Ohne", thumbs["original"], look == null && preset == null, enabled, onClick = { onLook(null) }) }
            item(key = "save") {
                val c = MaterialTheme.colorScheme.primary.copy(alpha = if (canSave) 1f else 0.4f)
                Column(
                    Modifier.fillMaxWidth().height(64.dp).clip(CARD).border(1.dp, c, CARD).clickable(enabled = canSave && enabled, onClick = onSave),
                    Arrangement.Center, Alignment.CenterHorizontally,
                ) {
                    Icon(Icons.Outlined.Add, null, Modifier.size(22.dp), tint = c)
                    Text("Vorlage", color = c, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }
            // Favoriten zuerst, dann eigene Vorlagen, dann Looks.
            val cards: List<Any> = (presets + LOOKS).sortedBy { if (favoriteId(it) in Favorites.ids) 0 else 1 }
            items(cards, key = { favoriteId(it) }) { c ->
                val id = favoriteId(c)
                val fav = id in Favorites.ids
                if (c is Look) LookCard(c.german, thumbs[id], c == look && preset == null, enabled, "+${sliding ?: strength}", fav, { onFavorite(id) }) { onLook(c) }
                else if (c is Preset) LookCard(c.name, thumbs[id], c.id == preset?.first?.id, enabled, "+${sliding ?: strength}", fav, { onFavorite(id) }, { onEdit(c) }) { onPreset(c) }
            }
        }
        Box(Modifier.fillMaxWidth().height(58.dp), contentAlignment = Alignment.Center) {
            if (preset != null) {
                val p = preset.first
                // Ohne Look und Korrekturen gäbe es bei 0 keine Ebene mehr, an der die Vorlage hängt.
                val min = if (p.onlyEffects) 5f else 0f
                Ruler("preset-${p.id}", "Stärke", strength.toFloat(), min..100f, 100f, 0, "", live.busy, onChange = { sliding = it.roundToInt(); live.preview { filterSteps(p, now, it) } }) {
                    sliding = null
                    live.commit({ filterSteps(p, now, it) })
                }
            } else if (look != null) {
                val steps = { v: Float -> lookLayer(now)?.let { steps(step("layer.setProps", JSONObject().put("layer", it.id).put("opacity", v / 100.0))) } ?: steps() }
                Ruler(look.id, "Stärke", strength.toFloat(), 0f..100f, 100f, 0, "", live.busy, onChange = { sliding = it.roundToInt(); live.preview { steps(it) } }) {
                    sliding = null
                    live.commit({ steps(it) })
                }
            } else Text(
                "Filter antippen · Bild gedrückt halten zeigt das Original", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
            )
        }
    }
}

fun favoriteId(c: Any) = when (c) { is Look -> "look-${c.id}"; is Preset -> "preset-${c.id}"; else -> "" }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LookCard(
    name: String, image: ImageBitmap?, on: Boolean, enabled: Boolean, value: String = "", favorite: Boolean = false,
    onFavorite: (() -> Unit)? = null, onLong: (() -> Unit)? = null, onClick: () -> Unit,
) {
    Box(
        Modifier.fillMaxWidth().height(64.dp).clip(CARD).background(MaterialTheme.colorScheme.surfaceVariant)
            .combinedClickable(enabled = enabled, onLongClick = onLong, onClick = onClick)
            .semantics { stateDescription = if (on) "gewählt" else "" },
    ) {
        if (image != null) Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        if (on) Box(Modifier.fillMaxSize().background(Color(0xB3FFFFFF)).border(BorderStroke(2.dp, MaterialTheme.colorScheme.primary), CARD))
        else Box(Modifier.fillMaxWidth().height(28.dp).align(Alignment.BottomCenter).background(Brush.verticalGradient(listOf(Color.Transparent, Color(0x99000000)))))
        if (on && value.isNotEmpty()) Text(value, Modifier.align(Alignment.Center).padding(bottom = 10.dp), fontSize = 15.sp, fontWeight = FontWeight.Medium)
        Text(
            name, Modifier.align(Alignment.BottomCenter).padding(horizontal = 4.dp, vertical = 3.dp), color = if (on) MaterialTheme.colorScheme.onSurface else Color.White,
            fontSize = 11.sp, lineHeight = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        if (onFavorite != null) Box(
            Modifier.align(Alignment.TopEnd).size(32.dp).clickable(onClick = onFavorite).semantics { contentDescription = if (favorite) "$name: kein Favorit mehr" else "$name: als Favorit" },
            contentAlignment = Alignment.Center,
        ) { Icon(if (favorite) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder, null, Modifier.size(15.dp), tint = if (favorite) MaterialTheme.colorScheme.primary else if (on) Color.Gray else Color.White) }
    }
}

private fun format(v: Float, decimals: Int, unit: String, default: Float): String {
    val n = if (decimals == 0) v.roundToInt().toString() else "%.${decimals}f".format(v)
    return (if (default == 0f && v > 0f && unit.isEmpty()) "+" else "") + n + unit
}

/** Alle Effekte als Raster; eingestellte zeigen ihren Wert statt des Symbols. Darunter die Lineale des gewählten. */
@Composable
fun EffectPanel(doc: DocInfo, state: EffectState, live: LiveEdit) {
    val now by rememberUpdatedState(doc)
    val item = state.item
    Column(Modifier.fillMaxWidth()) {
        // Beim Zurückkommen in den Reiter ist der gewählte Effekt zu sehen.
        val grid = rememberLazyGridState(state.items.indexOf(item).coerceAtLeast(0) / 4 * 4)
        LazyVerticalGrid(GridCells.Fixed(4), state = grid, modifier = Modifier.fillMaxWidth().height(if ((item?.params?.size ?: 1) > 1) 124.dp else 160.dp).padding(horizontal = 12.dp)) {
            items(state.items, key = { it.german }) { e ->
                val main = e.params[0]
                val v = main.get(doc)
                val used = e.params.any { p -> abs(p.get(doc) - p.default) > 0.0005f && (e.kind == null || v > 0f) }
                val on = e == item
                Column(
                    Modifier.fillMaxWidth().height(62.dp).clip(CARD).then(if (on) Modifier.border(1.5.dp, MaterialTheme.colorScheme.primary, CARD) else Modifier)
                        .clickable { state.item = if (on) null else e },
                    Arrangement.Center, Alignment.CenterHorizontally,
                ) {
                    Box(Modifier.height(26.dp), contentAlignment = Alignment.Center) {
                        if (used) Text(format(v, main.decimals, main.unit, main.default), color = MaterialTheme.colorScheme.primary, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                        else Icon(e.icon, null, Modifier.size(24.dp), tint = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                    }
                    Text(e.german, Modifier.padding(top = 4.dp), fontSize = 12.sp, lineHeight = 14.sp, maxLines = 1)
                }
            }
        }
        if (item == null) Box(Modifier.fillMaxWidth().height(58.dp), contentAlignment = Alignment.Center) {
            Text("Effekt antippen, dann am Lineal ziehen", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else item.params.forEach { p ->
            Ruler("${item.german}/${p.label}", p.label, p.get(doc), p.range, p.default, p.decimals, p.unit, live.busy, onChange = { v -> live.preview { p.steps(now, v) } }) { v ->
                live.commit({ p.steps(now, v) })
            }
        }
    }
}

/**
 * Lineal: die Striche wandern unter dem festen Zeiger. Doppelt tippen setzt auf [default] (Punkt) zurück.
 * Solange [busy], kommt der Wert noch nicht aus dem Dokument zurück, und der eigene gilt.
 */
@Composable
fun Ruler(
    id: String, label: String, value: Float, range: ClosedFloatingPointRange<Float>, default: Float, decimals: Int, unit: String, busy: Boolean,
    onChange: (Float) -> Unit, onDone: (Float) -> Unit,
) {
    var v by remember(id) { mutableFloatStateOf(value) }
    var dragging by remember(id) { mutableStateOf(false) }
    LaunchedEffect(id, value, busy, dragging) { if (!dragging && !busy) v = value }
    val change by rememberUpdatedState(onChange)
    val done by rememberUpdatedState(onDone)
    val span = range.endInclusive - range.start
    val ink = MaterialTheme.colorScheme.onSurface
    Row(Modifier.fillMaxWidth().height(58.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(76.dp), style = MaterialTheme.typography.bodySmall, maxLines = 1)
        Canvas(
            Modifier.weight(1f).height(48.dp).semantics { contentDescription = label; stateDescription = format(v, decimals, unit, default) }
                .pointerInput(id) {
                    var raw = 0f
                    fun round(x: Float): Float {
                        var k = 1f
                        repeat(decimals) { k *= 10f }
                        // Rastet beim Vorgabewert ein.
                        return if (abs(x - default) < span * 0.012f) default else (x * k).roundToInt() / k
                    }
                    detectHorizontalDragGestures(
                        onDragStart = { raw = v; dragging = true },
                        onDragEnd = { done(v); dragging = false },
                        onDragCancel = { done(v); dragging = false },
                    ) { c, dx ->
                        c.consume()
                        raw = (raw - dx / 260.dp.toPx() * span).coerceIn(range.start, range.endInclusive)
                        val next = round(raw)
                        if (next != v) { v = next; change(next) }
                    }
                }
                .pointerInput(id) { detectTapGestures(onDoubleTap = { if (v != default) { v = default; done(default) } }) },
        ) {
            val mid = size.width / 2f
            val full = 260.dp.toPx()
            fun at(x: Float) = mid + (x - v) / span * full
            val base = size.height - 8.dp.toPx()
            for (i in 0..40) {
                val x = at(range.start + span * i / 40f)
                if (x < 0f || x > size.width) continue
                val fade = 1f - abs(x - mid) / mid
                drawLine(ink.copy(alpha = 0.15f + 0.55f * fade), Offset(x, base - (if (i % 10 == 0) 12 else 8).dp.toPx()), Offset(x, base), 1.2.dp.toPx())
            }
            val dot = at(default)
            if (dot in 0f..size.width) drawCircle(ink, 2.2.dp.toPx(), Offset(dot, base - 19.dp.toPx()))
            drawLine(ink, Offset(mid, base - 26.dp.toPx()), Offset(mid, base), 2.dp.toPx())
        }
        Text(format(v, decimals, unit, default), Modifier.width(60.dp), textAlign = TextAlign.End, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.primary)
    }
}
