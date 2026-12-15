package app.photocraft.mobile

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Air
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.BlurCircular
import androidx.compose.material.icons.outlined.BlurLinear
import androidx.compose.material.icons.outlined.BlurOn
import androidx.compose.material.icons.outlined.CenterFocusWeak
import androidx.compose.material.icons.outlined.Colorize
import androidx.compose.material.icons.outlined.Contrast
import androidx.compose.material.icons.outlined.Cyclone
import androidx.compose.material.icons.outlined.Exposure
import androidx.compose.material.icons.outlined.FilterBAndW
import androidx.compose.material.icons.outlined.FilterCenterFocus
import androidx.compose.material.icons.outlined.Flare
import androidx.compose.material.icons.outlined.Grain
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Thermostat
import androidx.compose.material.icons.outlined.Vignette
import androidx.compose.material.icons.outlined.WaterDrop
import androidx.compose.material.icons.outlined.WbTwilight
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

// Aufbau der Ebenen, von unten: Foto · Effekte · Korrekturen · Look · Texte, Logos, Zeichnung.
// Die Ebene „Effekte“ ist eine Kopie des Fotos mit Blur, Glow, Körnung …; ihr Rezept steht in ihrem Namen.
// Ändert sich ein Wert, entsteht sie neu aus dem unveränderten (solange versteckten) Foto. So bleibt alles
// nachträglich änderbar, und Rückgängig und Wiederherstellen brauchen nichts Eigenes.

/** Ebene, die der Pinsel anlegt, wenn auf der gewählten nicht gemalt werden kann. */
const val DRAW_LAYER = "Zeichnung"

/** So beginnt der Name der Effektebene; dahinter steht das Rezept als JSON. */
const val FX_LAYER = "Effekte "

/** Regler eines Effekts. Der erste ist die Stärke: bei 0 ist der Effekt aus. */
data class EffectSlider(val key: String, val german: String, val default: Float, val range: ClosedFloatingPointRange<Float> = 0f..100f, val unit: String = "")

/** Wofür die Schritte gebaut werden: Bildgröße in Bildpunkten, [center] = Mitte (0..1). */
class EffectInput(private val values: Map<String, Float>, private val width: Int, private val height: Int, val center: Offset) {
    private val side = max(width, height).toFloat()
    val megapixels = width * height / 1e6f
    val landscape = width > height

    /** Diagonale im Verhältnis zur längsten Seite. */
    val diagonal = hypot(width.toFloat(), height.toFloat()) / side


    fun s(key: String) = values.getValue(key)

    /** Reglerwert → Bildpunkte: [share] der längsten Seite bei 100 %, unten feiner einstellbar. */
    fun px(key: String, share: Float, limit: Float = 2000f) = (side * share * (s(key) / 100f).pow(1.5f)).coerceIn(0.3f, limit)
    fun length(share: Float) = side * share
}

/** Ein Bildfilter. [centered]: die Mitte lässt sich durch Tippen aufs Bild setzen. */
class EffectKind(val german: String, val sliders: List<EffectSlider>, val centered: Boolean = false, val build: EffectInput.() -> List<JSONObject>)

private fun json(vararg p: Pair<String, Any>) = JSONObject().apply { p.forEach { (k, v) -> put(k, if (v is Float) v.toDouble() else v) } }

/** Bei großen Bildern mit einfacherer Qualität, sonst dauert das Übernehmen auf dem Handy zu lange. */
private fun EffectInput.radial(method: String, amount: Float) = step("filter.blur.radialBlur", json(
    "amount" to amount.coerceAtLeast(1f), "method" to method, "quality" to if (megapixels > 5f) "draft" else "good", "centerX" to center.x, "centerY" to center.y))

/** Unscharfe Kopie mit [mode] und [opacity] (0–100) über das Bild legen. */
private fun blend(radius: Float, mode: String, opacity: Float) = listOf(
    step("layer.duplicate", JSONObject()),
    step("filter.blur.gaussianBlur", json("radius" to radius.coerceIn(0.3f, 1000f)), "radius"),
    step("layer.setProps", json("blend" to mode, "opacity" to opacity / 100f)),
    step("layer.mergeDown", JSONObject()),
)

private val STRENGTH = EffectSlider("s", "Stärke", 0f)
private val ANGLE = EffectSlider("a", "Winkel", 0f, -90f..90f, "°")

/** Alle Bildfilter in der Reihenfolge, in der sie wirken: erst Unschärfe, zuletzt das Korn. */
val EFFECT_KINDS = listOf(
    EffectKind("Blur", listOf(STRENGTH)) { listOf(step("filter.blur.gaussianBlur", json("radius" to px("s", 0.05f, 1000f)), "radius")) },
    // Runde Schärfezone mit weichem Übergang, ringsum unscharf.
    EffectKind("Porträt", listOf(STRENGTH, EffectSlider("r", "Kreis", 45f), EffectSlider("f", "Übergang", 50f)), centered = true) {
        val r = 0.05f + 0.85f * s("r") / 100f
        listOf(step("filter.blurGallery.irisBlur", json(
            "blur" to px("s", 0.05f, 500f), "centerX" to center.x, "centerY" to center.y, "radiusX" to r, "radiusY" to r,
            "feather" to (1f - s("f") / 100f).coerceIn(0f, 0.98f)), "blur"))
    },
    EffectKind("Bokeh", listOf(STRENGTH, EffectSlider("l", "Lichter", 25f))) {
        listOf(step("filter.blur.lensBlur", json("radius" to px("s", 0.03f, 100f), "brightness" to s("l"), "threshold" to 215f), "radius"))
    },
    EffectKind("Miniatur", listOf(STRENGTH, EffectSlider("f", "Band", 20f), ANGLE), centered = true) {
        listOf(step("filter.blurGallery.tiltShift", json(
            "blur" to px("s", 0.05f, 500f), "centerX" to center.x, "centerY" to center.y, "angle" to s("a"), "focus" to s("f") / 200f, "transition" to 0.2f), "blur"))
    },
    EffectKind("Bewegung", listOf(STRENGTH, ANGLE)) {
        listOf(step("filter.blur.motionBlur", json("distance" to px("s", 0.25f).coerceAtLeast(1f), "angle" to s("a")), "distance"))
    },
    EffectKind("Zoom", listOf(STRENGTH), centered = true) { listOf(radial("zoom", s("s") * 0.6f)) },
    EffectKind("Wirbel", listOf(STRENGTH), centered = true) { listOf(radial("spin", s("s") * 0.4f)) },
    EffectKind("Soft Blur", listOf(STRENGTH)) { blend(length(0.007f), "normal", s("s")) },
    EffectKind("Glow", listOf(EffectSlider("o", "Stärke", 0f), EffectSlider("s", "Weichheit", 50f))) { blend(px("s", 0.055f, 1000f), "screen", s("o") * 0.8f) },
    EffectKind("Vignette", listOf(STRENGTH)) {
        // Verlauf statt Objektivkorrektur: die bräuchte bei 50 Megapixeln über 3 GB.
        val stops = JSONArray("""[[0,"#ffffff"],[0.35,"#ffffff"],[1,"#000000"]]""")
        listOf(
            step("layer.newFillLayer.gradient", json("style" to "radial", "scale" to diagonal * 100f, "angle" to if (landscape) 0 else 90, "stops" to stops)),
            step("layer.setProps", json("blend" to "multiply", "opacity" to s("s") * 0.009f, "clipped" to true)),
            step("layer.mergeDown", JSONObject()),
        )
    },
    EffectKind("Körnung", listOf(STRENGTH)) {
        // „amount“ wird für die Vorschau mit verkleinert: feines Korn wirkt auf dem eingepassten Bild schwächer.
        listOf(step("filter.noise.addNoise", json("amount" to s("s") * 0.5f, "monochromatic" to true), "amount"))
    },
)

/** Namen aus älteren Vorlagen. */
private val OLD_NAMES = mapOf("Weich" to "Blur", "Traum" to "Glow")

private fun kindOf(e: JSONObject): EffectKind? = e.optString("kind").let { n -> EFFECT_KINDS.firstOrNull { it.german == (OLD_NAMES[n] ?: n) } }

private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }

/** Schritte eines Rezept-Eintrags für dieses Bild; die Effektebene muss schon gewählt sein. */
private fun effectSteps(e: JSONObject, doc: DocInfo): List<JSONObject> {
    val kind = kindOf(e) ?: return emptyList()
    val v = e.getJSONObject("values")
    val values = kind.sliders.associate { it.key to v.optDouble(it.key, it.default.toDouble()).toFloat() }
    if (values.getValue(kind.sliders[0].key) <= 0f) return emptyList()
    val center = Offset(e.optDouble("x", 0.5).toFloat(), e.optDouble("y", 0.5).toFloat())
    return kind.build(EffectInput(values, doc.width, doc.height, center))
}

fun recipeEntry(kind: String, values: Map<String, Float>, center: Offset = Offset(0.5f, 0.5f)): JSONObject {
    fun short(v: Float, k: Float) = (v * k).roundToInt() / k.toDouble()
    return JSONObject().put("kind", kind).put("values", JSONObject().apply { values.forEach { (k, v) -> put(k, short(v, 10f)) } }).apply {
        if (EFFECT_KINDS.first { it.german == kind }.centered) put("x", short(center.x, 1000f)).put("y", short(center.y, 1000f))
    }
}

fun fxLayer(doc: DocInfo): LayerItem? = doc.layers.firstOrNull { it.kind == "Pixel" && it.name.startsWith(FX_LAYER) }

/** Die eingeschalteten Effekte, so wie sie im Namen der Effektebene stehen. */
fun recipe(doc: DocInfo): List<JSONObject> =
    fxLayer(doc)?.let { l -> runCatching { JSONArray(l.name.removePrefix(FX_LAYER)).objects() }.getOrNull() } ?: emptyList()

fun sameRecipe(a: List<JSONObject>, b: List<JSONObject>): Boolean {
    fun key(e: JSONObject) = kindOf(e)?.german to kindOf(e)?.sliders?.map { e.getJSONObject("values").optDouble(it.key, it.default.toDouble()).roundToInt() }
    return a.map(::key).toSet() == b.map(::key).toSet()
}

/** Das Foto, auf das Effekte wirken: unter der Effektebene, sonst die gewählte Pixel-Ebene, sonst die unterste sichtbare. */
fun photoLayer(doc: DocInfo): LayerItem? {
    val fx = fxLayer(doc)
    if (fx != null) return doc.layers.getOrNull(doc.layers.indexOf(fx) + 1)?.takeIf { it.kind == "Pixel" } ?: doc.layers.lastOrNull { it.kind == "Pixel" && it != fx }
    return doc.active?.takeIf { it.kind == "Pixel" && it.visible && it.name != DRAW_LAYER } ?: doc.layers.lastOrNull { it.kind == "Pixel" && it.visible }
}

private fun photo(doc: DocInfo) = photoLayer(doc) ?: error("Es gibt kein sichtbares Bild, auf das der Filter wirken kann.")

private fun select(id: Long) = step("layer.select", JSONObject().put("layer", id))

/** Wählt die Ebene, über der Korrekturen liegen: Effekte oder Foto. */
fun selectBase(doc: DocInfo) = select((fxLayer(doc) ?: photo(doc)).id)

/** Wählt wieder die Ebene von vorher; ersetzte Ebenen gibt es nicht mehr, dann das Foto. */
fun restoreActive(doc: DocInfo): JSONObject? {
    val a = doc.active
    return if (a == null || a == fxLayer(doc) || a == lookLayer(doc)) photoLayer(doc)?.let { select(it.id) } else select(a.id)
}

/**
 * Baut die Effektebene nach [recipe] neu auf; danach ist sie (oder ohne Effekte das Foto) gewählt.
 * Mit "bake" markierte Schritte darf die Brücke bei großen Bildern im vollen Bild später nachholen.
 */
fun fxSteps(doc: DocInfo, recipe: List<JSONObject>, mark: PresetMark? = null): List<JSONObject> = buildList {
    val photo = photo(doc)
    fxLayer(doc)?.let { add(step("layer.delete", JSONObject().put("layer", it.id))) }
    add(step("layer.setProps", JSONObject().put("layer", photo.id).put("visible", true)))
    add(select(photo.id))
    val on = recipe.map { it to effectSteps(it, doc) }.filter { it.second.isNotEmpty() }.sortedBy { EFFECT_KINDS.indexOf(kindOf(it.first)) }
    if (on.isEmpty()) return@buildList
    add(step("layer.duplicate", JSONObject().put("layer", photo.id)))
    on.forEach { (_, s) -> s.forEach { add(it.put("bake", true)) } }
    add(step("layer.setProps", JSONObject().put("name", FX_LAYER + JSONArray(on.map { it.first }) + (mark ?: ""))))
    add(step("layer.setProps", JSONObject().put("layer", photo.id).put("visible", false)))
}

// ---------------------------------------------------------------- Einträge im Reiter „Effekt“

/** Ein Lineal: Wert aus dem Dokument lesen, Schritte für einen neuen Wert bauen. */
class EffectParam(
    val label: String, val range: ClosedFloatingPointRange<Float>, val default: Float, val decimals: Int, val unit: String,
    val get: (DocInfo) -> Float, val steps: (DocInfo, Float) -> JSONArray,
)

class EffectItem(val german: String, val icon: ImageVector, val params: List<EffectParam>, val kind: EffectKind? = null)

private val ADJUST_NAMES = mapOf(
    "brightnessContrast" to "Helligkeit", "hueSaturation" to "Farbe", "vibrance" to "Wärme", "exposure" to "Belichtung", "blackWhite" to "Schwarzweiß")
val ADJUST_KINDS = ADJUST_NAMES.keys.toList()
fun adjustName(kind: String) = ADJUST_NAMES[kind] ?: kind

/** Korrekturebene dieser Art: die aktive, sonst die oberste. */
fun adjustLayer(kind: String, doc: DocInfo): LayerItem? {
    fun LayerItem.fits() = adjust?.optString("kind") == kind
    return doc.active?.takeIf { it.fits() } ?: doc.layers.firstOrNull { it.fits() }
}

fun newAdjust(kind: String) = step("layer.newAdjustmentLayer.$kind", JSONObject().put("name", adjustName(kind)))

/** Steht für die Deckkraft der Korrekturebene statt für einen ihrer Werte. */
private const val OPACITY = "opacity"

private fun adjust(kind: String, key: String, label: String, range: ClosedFloatingPointRange<Float>, decimals: Int = 0, default: Float = 0f) = EffectParam(
    label, range, default, decimals, "",
    get = { d ->
        val l = adjustLayer(kind, d)
        if (l == null) default else if (key == OPACITY) l.opacity.toFloat() else l.adjust?.optDouble(key, default.toDouble())?.toFloat() ?: default
    },
    steps = { d, v ->
        val l = adjustLayer(kind, d)
        val p = JSONObject().apply { if (l != null) put("layer", l.id) }
        val set = if (key == OPACITY) step("layer.setProps", p.put("opacity", v / 100.0)) else step("layer.setAdjustment", p.put(key, v.toDouble()))
        if (l != null) steps(set) else steps(selectBase(d), newAdjust(kind), set, restoreActive(d))
    },
)

/** Auswahl im Reiter „Effekt“ und Werte von Effekten, deren Stärke noch 0 ist. */
class EffectState {
    var item by mutableStateOf<EffectItem?>(null)
    private var draft by mutableStateOf(mapOf<String, Float>())
    private var centers by mutableStateOf(mapOf<String, Offset>())

    val items: List<EffectItem> = listOf(
        EffectItem("Helligkeit", Icons.Outlined.LightMode, listOf(adjust("brightnessContrast", "brightness", "Helligkeit", -150f..150f))),
        EffectItem("Kontrast", Icons.Outlined.Contrast, listOf(adjust("brightnessContrast", "contrast", "Kontrast", -50f..100f))),
        EffectItem("Sättigung", Icons.Outlined.Palette, listOf(adjust("hueSaturation", "saturation", "Sättigung", -100f..100f))),
        EffectItem("Wärme", Icons.Outlined.Thermostat, listOf(adjust("vibrance", "temperature", "Wärme", -100f..100f))),
        fx("Blur", Icons.Outlined.WaterDrop),
        fx("Soft Blur", Icons.Outlined.BlurOn),
        fx("Glow", Icons.Outlined.Flare),
        fx("Körnung", Icons.Outlined.Grain),
        fx("Porträt", Icons.Outlined.BlurCircular),
        fx("Bokeh", Icons.Outlined.FilterCenterFocus),
        fx("Vignette", Icons.Outlined.Vignette),
        EffectItem("Schwarzweiß", Icons.Outlined.FilterBAndW, listOf(adjust("blackWhite", OPACITY, "Stärke", 0f..100f))),
        EffectItem("Belichtung", Icons.Outlined.Exposure, listOf(
            adjust("exposure", "exposure", "Belichtung", -5f..5f, 2), adjust("exposure", "offset", "Versatz", -0.5f..0.5f, 3), adjust("exposure", "gamma", "Gamma", 0.1f..3f, 2, 1f))),
        EffectItem("Farbton", Icons.Outlined.Colorize, listOf(
            adjust("hueSaturation", "hue", "Farbton", -180f..180f), adjust("hueSaturation", "lightness", "Aufhellen", -100f..100f))),
        EffectItem("Tönung", Icons.Outlined.WbTwilight, listOf(adjust("vibrance", "tint", "Tönung", -100f..100f))),
        EffectItem("Dynamik", Icons.Outlined.AutoAwesome, listOf(adjust("vibrance", "vibrance", "Dynamik", -100f..100f))),
        fx("Miniatur", Icons.Outlined.BlurLinear),
        fx("Bewegung", Icons.Outlined.Air),
        fx("Zoom", Icons.Outlined.CenterFocusWeak),
        fx("Wirbel", Icons.Outlined.Cyclone),
    )

    fun reset() {
        item = null
        draft = emptyMap()
        centers = emptyMap()
    }

    private fun entry(kind: EffectKind, doc: DocInfo) = recipe(doc).firstOrNull { it.getString("kind") == kind.german }

    private fun value(kind: EffectKind, s: EffectSlider, doc: DocInfo): Float =
        entry(kind, doc)?.getJSONObject("values")?.optDouble(s.key, s.default.toDouble())?.toFloat()
            ?: if (s == kind.sliders[0]) 0f else draft["${kind.german}/${s.key}"] ?: s.default

    fun center(kind: EffectKind, doc: DocInfo): Offset = entry(kind, doc)?.takeIf { it.has("x") }?.let { Offset(it.getDouble("x").toFloat(), it.getDouble("y").toFloat()) }
        ?: centers[kind.german] ?: Offset(0.5f, 0.5f)

    private fun change(kind: EffectKind, doc: DocInfo, values: Map<String, Float>, center: Offset): JSONArray {
        val others = recipe(doc).filter { it.getString("kind") != kind.german }
        val on = values.getValue(kind.sliders[0].key) > 0f
        return steps(*fxSteps(doc, if (on) others + recipeEntry(kind.german, values, center) else others, fxLayer(doc)?.preset).toTypedArray(), restoreActive(doc))
    }

    private fun values(kind: EffectKind, doc: DocInfo) = kind.sliders.associate { it.key to value(kind, it, doc) }

    /** Neue Mitte merken; Schritte nur, wenn der Effekt schon an ist. */
    fun moveCenter(kind: EffectKind, doc: DocInfo, at: Offset): (() -> JSONArray)? {
        centers = centers + (kind.german to at)
        return if (entry(kind, doc) == null) null else { { change(kind, doc, values(kind, doc), at) } }
    }

    private fun fx(name: String, icon: ImageVector): EffectItem {
        val kind = EFFECT_KINDS.first { it.german == name }
        return EffectItem(name, icon, kind.sliders.mapIndexed { i, s ->
            EffectParam(s.german, s.range, if (i == 0) 0f else s.default, 0, s.unit, get = { value(kind, s, it) }, steps = { d, v ->
                if (i > 0) draft = draft + ("$name/${s.key}" to v)
                change(kind, d, values(kind, d) + (s.key to v), center(kind, d))
            })
        }, kind)
    }
}
