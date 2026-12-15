package app.photocraft.mobile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/** Ebene, die der Pinsel anlegt, wenn auf der gewählten nicht gemalt werden kann. */
const val DRAW_LAYER = "Zeichnung"

/** Regler eines Effekts; meist 0–100 %. */
data class EffectSlider(val key: String, val german: String, val default: Float, val range: ClosedFloatingPointRange<Float> = 1f..100f, val unit: String = " %")

/** Wofür die Schritte gebaut werden: [side] = längste Bildseite in Bildpunkten, [center] = Mitte (0..1). */
class EffectInput(private val values: Map<String, Float>, private val side: Float, val megapixels: Float, val center: Offset) {
    fun s(key: String) = values.getValue(key)

    /** Reglerwert → Bildpunkte: [share] der längsten Seite bei 100 %, unten feiner einstellbar. */
    fun px(key: String, share: Float, limit: Float = 2000f) = (side * share * (s(key) / 100f).pow(1.5f)).coerceIn(0.3f, limit)
}

/** Ein Bildfilter mit Vorschau. [centered]: die Mitte lässt sich durch Tippen aufs Bild setzen. */
class EffectKind(
    val german: String,
    val icon: ImageVector,
    val sliders: List<EffectSlider>,
    val centered: Boolean = false,
    val build: EffectInput.() -> List<JSONObject>,
)

private fun json(vararg p: Pair<String, Any>) = JSONObject().apply { p.forEach { (k, v) -> put(k, if (v is Float) v.toDouble() else v) } }

/** Bei großen Bildern mit einfacherer Qualität, sonst dauert das Übernehmen auf dem Handy zu lange. */
private fun EffectInput.radial(method: String, amount: Float) = step("filter.blur.radialBlur", json(
    "amount" to amount.coerceAtLeast(1f), "method" to method, "quality" to if (megapixels > 5f) "draft" else "good", "centerX" to center.x, "centerY" to center.y))

private val STRENGTH = EffectSlider("s", "Stärke", 35f)
private val ANGLE = EffectSlider("a", "Winkel", 0f, -90f..90f, "°")

val BLUR_KINDS = listOf(
    EffectKind("Weich", Icons.Outlined.BlurOn, listOf(STRENGTH)) {
        listOf(step("filter.blur.gaussianBlur", json("radius" to px("s", 0.05f, 1000f)), "radius"))
    },
    // Runde Schärfezone mit weichem Übergang, ringsum unscharf.
    EffectKind("Porträt", Icons.Outlined.BlurCircular, listOf(STRENGTH, EffectSlider("r", "Schärfe-Kreis", 45f), EffectSlider("f", "Übergang", 50f)), centered = true) {
        val r = 0.05f + 0.85f * s("r") / 100f
        listOf(step("filter.blurGallery.irisBlur", json(
            "blur" to px("s", 0.05f, 500f), "centerX" to center.x, "centerY" to center.y, "radiusX" to r, "radiusY" to r,
            "feather" to (1f - s("f") / 100f).coerceIn(0f, 0.98f)), "blur"))
    },
    EffectKind("Traum", Icons.Outlined.AutoAwesome, listOf(EffectSlider("o", "Stärke", 50f), EffectSlider("s", "Weichheit", 40f))) {
        listOf(
            step("filter.blur.gaussianBlur", json("radius" to px("s", 0.05f, 1000f)), "radius"),
            step("edit.fade", json("mode" to "screen", "opacity" to s("o"))),
        )
    },
    EffectKind("Bokeh", Icons.Outlined.FilterCenterFocus, listOf(EffectSlider("s", "Stärke", 50f), EffectSlider("l", "Lichter", 25f, 0f..100f))) {
        listOf(step("filter.blur.lensBlur", json("radius" to px("s", 0.03f, 100f), "brightness" to s("l"), "threshold" to 215f), "radius"))
    },
    EffectKind("Miniatur", Icons.Outlined.BlurLinear, listOf(STRENGTH, EffectSlider("f", "Schärfe-Band", 20f, 0f..100f), ANGLE), centered = true) {
        listOf(step("filter.blurGallery.tiltShift", json(
            "blur" to px("s", 0.05f, 500f), "centerX" to center.x, "centerY" to center.y, "angle" to s("a"), "focus" to s("f") / 200f, "transition" to 0.2f), "blur"))
    },
    EffectKind("Bewegung", Icons.Outlined.Air, listOf(STRENGTH, ANGLE)) {
        listOf(step("filter.blur.motionBlur", json("distance" to px("s", 0.25f).coerceAtLeast(1f), "angle" to s("a")), "distance"))
    },
    EffectKind("Zoom", Icons.Outlined.CenterFocusWeak, listOf(STRENGTH), centered = true) { listOf(radial("zoom", s("s") * 0.6f)) },
    EffectKind("Wirbel", Icons.Outlined.Cyclone, listOf(STRENGTH), centered = true) { listOf(radial("spin", s("s") * 0.4f)) },
)

val GRAIN_KINDS = listOf(
    EffectKind("Körnung", Icons.Outlined.Grain, listOf(EffectSlider("s", "Stärke", 25f))) {
        // „amount“ wird für die Vorschau mit verkleinert: feines Korn wirkt auf dem eingepassten Bild schwächer.
        listOf(step("filter.noise.addNoise", json("amount" to s("s") * 0.5f, "monochromatic" to true), "amount"))
    },
)

/** Bildfilter brauchen eine Pixel-Ebene: die gewählte (außer der Zeichnung), sonst die unterste sichtbare (normalerweise das Foto). */
fun photoLayer(doc: DocInfo): LayerItem? =
    doc.active?.takeIf { it.kind == "Pixel" && it.visible && it.name != DRAW_LAYER } ?: doc.layers.lastOrNull { it.kind == "Pixel" && it.visible }

/** Schritte eines gemerkten Effekts ([EffectState.snapshot]) für dieses Bild; das Foto muss schon gewählt sein. */
fun effectSteps(e: JSONObject, doc: DocInfo): List<JSONObject> {
    val kind = (BLUR_KINDS + GRAIN_KINDS).firstOrNull { it.german == e.getString("kind") } ?: return emptyList()
    val v = e.getJSONObject("values")
    val values = kind.sliders.associate { it.key to v.optDouble(it.key, it.default.toDouble()).toFloat() }
    return kind.build(EffectInput(values, max(doc.width, doc.height).toFloat(), doc.width * doc.height / 1e6f, effectCenter(e)))
}

/** Auswahl und Reglerwerte des gerade offenen Effekts. */
class EffectState {
    var kind by mutableStateOf(BLUR_KINDS[0])
    var center by mutableStateOf(Offset(0.5f, 0.5f))
    private var values by mutableStateOf(mapOf<String, Float>())

    fun open(kinds: List<EffectKind>) {
        center = Offset(0.5f, 0.5f)
        values = emptyMap()
        kind = kinds[0]
    }

    fun value(s: EffectSlider) = values["${kind.german}/${s.key}"] ?: s.default
    fun set(s: EffectSlider, v: Float) { values = values + ("${kind.german}/${s.key}" to v) }

    /** Art, Reglerwerte und Mitte, zum Merken in einer Vorlage. */
    fun snapshot(): JSONObject = JSONObject().put("kind", kind.german).put("x", center.x.toDouble()).put("y", center.y.toDouble())
        .put("values", JSONObject().apply { kind.sliders.forEach { put(it.key, value(it).toDouble()) } })

    fun steps(doc: DocInfo) = steps(*buildList {
        val photo = photoLayer(doc) ?: error("Es gibt kein sichtbares Bild, auf das der Filter wirken kann.")
        val before = doc.active?.id
        add(step("layer.select", JSONObject().put("layer", photo.id)))
        addAll(effectSteps(snapshot(), doc))
        if (before != null && before != photo.id) add(step("layer.select", JSONObject().put("layer", before)))
    }.toTypedArray())
}

/** Bedienfeld für Blur und Körnung: Art wählen, schieben, mit ✓ übernehmen oder mit ✕ verwerfen. */
@Composable
fun EffectPanel(title: String, kinds: List<EffectKind>, state: EffectState, doc: DocInfo, live: LiveEdit, onApplied: (JSONObject) -> Unit, onClose: () -> Unit) {
    LaunchedEffect(state.kind, state.center) { live.preview { state.steps(doc) } }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { live.cancel(); onClose() }, enabled = !live.busy) { Icon(Icons.Outlined.Close, "Verwerfen") }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                if (state.kind.centered) Text("Aufs Bild tippen: Mitte setzen", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = { 
                val used = state.snapshot()
                live.commit({ state.steps(doc) }) { onApplied(used); onClose() }
            }, enabled = !live.busy) {
                if (live.busy) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                else Icon(Icons.Outlined.Check, "Übernehmen", tint = MaterialTheme.colorScheme.primary)
            }
        }
        state.kind.sliders.forEach { s ->
            LabeledSlider(s.german, state.value(s), s.range, { "${it.roundToInt()}${s.unit}" }, onChange = {
                state.set(s, it)
                live.preview { state.steps(doc) }
            }) { state.set(s, it) }
        }
        if (kinds.size > 1) {
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                kinds.forEach { k ->
                    val tint = if (k === state.kind) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    Column(
                        Modifier.clip(MaterialTheme.shapes.medium).clickable(enabled = !live.busy) { state.kind = k }.padding(horizontal = 10.dp, vertical = 8.dp).widthIn(min = 56.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(k.icon, null, Modifier.size(26.dp), tint = tint)
                        Text(k.german, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = tint)
                    }
                }
            }
        }
    }
}
