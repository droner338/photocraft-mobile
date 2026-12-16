package app.photocraft.mobile

import android.app.ActivityManager
import android.content.Intent
import java.io.File
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.HapticFeedbackConstants
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.FilledTonalButton
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.positionChange
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.max
import kotlin.math.min

class MainActivity : ComponentActivity() {
    /** Bild aus „Öffnen mit“/„Teilen an“, das der Editor noch laden soll. */
    private var incoming by mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
        window.isNavigationBarContrastEnforced = false
        NativeEngine.init(filesDir.absolutePath, cacheDir.absolutePath, memoryLimitMb())
        if (savedInstanceState == null) incoming = intentUri(intent)
        val ctx = applicationContext
        Thread { runCatching { FontStore.loadAll(ctx) } }.start() // eigene Schriften für Textebenen
        setContent {
            MaterialTheme(colorScheme = PhotoCraftColors) {
                Surface(Modifier.fillMaxSize()) { EditorScreen(incoming) { incoming = null } }
            }
        }
    }

    /** Beim Verlassen sichern: Android darf die App im Hintergrund beenden, dann wäre die Bearbeitung weg. */
    override fun onStop() {
        super.onStop()
        val dir = filesDir
        Thread {
            runCatching {
                val st = JSONObject(NativeEngine.state())
                if ((st.optJSONArray("layers")?.length() ?: 0) == 0 || !st.optBoolean("canUndo")) return@runCatching
                val tmp = File(dir, "autosave.tmp.pcraft").apply { delete() }
                NativeEngine.query("file.saveACopy", JSONObject().put("path", tmp.absolutePath).put("draft", true).toString())
                if (tmp.length() > 0) {
                    File(dir, AUTOSAVE_NAME).writeText(currentFileName)
                    if (tmp.renameTo(File(dir, AUTOSAVE))) File(dir, OLD_AUTOSAVE).delete()
                }
            }
        }.start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intentUri(intent)?.let { incoming = it }
    }

    private fun intentUri(intent: Intent?): Uri? = when (intent?.action) {
        Intent.ACTION_VIEW, Intent.ACTION_EDIT -> intent.data
        Intent.ACTION_SEND -> intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else -> null
    }

    /** 35 % des Geräte-RAMs, zwischen 512 MB und 4 GB (S23+: ~2,7 GB, S26 Ultra: ~4 GB). */
    private fun memoryLimitMb(): Int {
        val info = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        val mb = (info.totalMem / (1024 * 1024) * 35 / 100).toInt()
        return mb.coerceIn(512, 4096)
    }
}

/** Ansicht aufs Bild: Bildpunkt (x, y) liegt auf dem Schirm bei (x·scale + ox, y·scale + oy). */
private class CanvasView {
    var imageW = 0f
    var imageH = 0f
    var viewW = 1f
    var viewH = 1f
    var scale = 1f
    var ox = 0f
    var oy = 0f

    /** Zählt jede Ansichtsänderung, damit Compose-Overlays (Strich, Freistellrahmen) mitziehen. */
    var tick by mutableIntStateOf(0)

    val fitScale: Float get() = if (imageW <= 0f) 1f else min(viewW / imageW, viewH / imageH)

    fun fit() {
        scale = fitScale
        ox = (viewW - imageW * scale) / 2f
        oy = (viewH - imageH * scale) / 2f
        push()
    }

    /** Zoomt um den Punkt [c] und verschiebt um [pan] (Bildschirmpixel). */
    fun transform(c: Offset, pan: Offset, zoom: Float) {
        val newScale = (scale * zoom).coerceIn(fitScale * 0.25f, 32f)
        val f = newScale / scale
        ox = c.x - (c.x - ox) * f + pan.x
        oy = c.y - (c.y - oy) * f + pan.y
        scale = newScale
        push()
    }

    /** Doppeltipp: eingepasst ↔ 100 % (bzw. deutlich näher bei kleinen Bildern) am Tipp-Punkt. */
    fun toggleZoom(at: Offset) {
        if (scale > fitScale * 1.05f) {
            fit()
        } else {
            transform(at, Offset.Zero, max(1f, fitScale * 3f) / scale)
        }
    }

    fun toDoc(p: Offset) = Offset((p.x - ox) / scale, (p.y - oy) / scale)
    fun toScreen(p: Offset) = Offset(p.x * scale + ox, p.y * scale + oy)

    /** Lage [b] einer Ebene auf dem Schirm. */
    fun box(b: LayerBox) = LayerBox(toScreen(b.center), b.w * scale, b.h * scale, b.angle)

    fun push() {
        NativeEngine.setView(scale, ox, oy)
        tick++
    }
}

private enum class Tool { View, Crop, Paint, Text, Move }

/** Meldung nach dem Speichern über den Download-Knopf (als Popup angezeigt). */
private const val SAVED_MSG = "saved"
private const val SHARED_MSG = "shared"
private const val PRESET_MSG = "Vorlage gespeichert"

/** Oberste Ebene, wenn darauf schon gezeichnet wurde. */
private fun drawLayer(doc: DocInfo?): LayerItem? = doc?.layers?.firstOrNull()?.takeIf { it.kind == "Pixel" && it.name == DRAW_LAYER && it.visible }

/** So lange den Finger ruhig halten, bis das Vorher-Bild erscheint. */
private const val HOLD_MS = 280L

/** Hintergrund um das Bild (wie die Löschfarbe im Renderer). */
private val CANVAS_BG = Color(0xFFF4F2F4)

/** Reiter unten im Editor. */
private enum class Tab(val label: String) { Filter("FILTER"), Effect("EFFEKT"), Text("TEXT"), Insert("EINFÜGEN"), Image("BILD") }

/** Helles Farbschema mit Rosa als Akzent. */
private val PhotoCraftColors = lightColorScheme(
    primary = Color(0xFFD9508A),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFB3D1),
    onPrimaryContainer = Color(0xFF2B1020),
    secondaryContainer = Color(0xFFFFD9E7),
    onSecondaryContainer = Color(0xFF3A1428),
    background = Color.White,
    surface = Color.White,
    surfaceContainerLow = Color(0xFFFAF7F8),
    surfaceContainer = Color(0xFFF5F1F3),
    surfaceContainerHigh = Color(0xFFF0EBEE),
    surfaceVariant = Color(0xFFEFEAEC),
)

/** Was ein Finger beim Freistellen greift. */
private enum class CropGrip { None, Move, TL, TR, BL, BR }

private sealed interface LoadState {
    data object Idle : LoadState
    data object Loading : LoadState
    data class Done(val info: String) : LoadState
    data class Failed(val message: String) : LoadState
}

private fun f1(v: Float) = String.format(Locale.ROOT, "%.1f", v)

@Composable
private fun EditorScreen(incoming: Uri?, onIncomingTaken: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val view = remember { CanvasView() }
    var state by remember { mutableStateOf<LoadState>(LoadState.Idle) }
    var doc by remember { mutableStateOf<DocInfo?>(null) }
    var showLayers by remember { mutableStateOf(false) }
    var showImage by remember { mutableStateOf(false) }
        var lastAction by remember { mutableStateOf("") }
    var tool by remember { mutableStateOf(Tool.View) }
    var tab by remember { mutableStateOf(Tab.Filter) }
    val brush = remember { BrushState() }
    // Laufender Strich: Bildschirmpunkte für die Vorschau, Bildpunkte mit Druck für die Engine.
    val preview = remember { mutableStateListOf<Offset>() }
    val strokePts = remember { ArrayList<FloatArray>() }
    var crop by remember { mutableStateOf(Rect.Zero) }
    var textAt by remember { mutableStateOf<Offset?>(null) }
    var textEdit by remember { mutableStateOf<LayerItem?>(null) }
    var look by remember { mutableStateOf(TextLook()) }
    val effect = remember { EffectState() }
    var comparing by remember { mutableStateOf(false) }
    // Vorlagen: offene Auswahl, Speichern- und Bearbeiten-Dialog; dazu, was sich beim Speichern merken lässt.
    var presets by remember { mutableStateOf<PresetType?>(null) }
    var presetSave by remember { mutableStateOf<Pair<PresetType, LayerItem?>?>(null) }
    var presetEdit by remember { mutableStateOf<Preset?>(null) }
    var lastPreset by remember { mutableStateOf<Pair<String, Int>?>(null) } // Vorlage und Stelle im Verlauf
    var swapping by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { PresetStore.load(context); Favorites.load(context) }
    // Kacheln der Filterauswahl und der kurz eingeblendete Name des gewählten Looks.
    var opened by remember { mutableIntStateOf(0) }
    var shape by remember { mutableIntStateOf(0) }
    val thumbs = remember { mutableStateMapOf<String, androidx.compose.ui.graphics.ImageBitmap>() }
    var banner by remember { mutableStateOf<Look?>(null) }
    var showExport by remember { mutableStateOf(false) }
    var bigFile by remember { mutableStateOf<Pair<Uri, Long>?>(null) }

    fun adopt(info: DocInfo) {
        doc = info
        // Rückgängig gemacht: zählt nicht mehr als angewendet.
        if ((lastPreset?.second ?: 0) > info.past) lastPreset = null
        if (info.width.toFloat() != view.imageW || info.height.toFloat() != view.imageH) {
            view.imageW = info.width.toFloat()
            view.imageH = info.height.toFloat()
            view.fit()
        }
    }

    // Engine-Befehl auf einem Hintergrund-Thread; danach Ebenen und Rückgängig-Zustand aktualisieren.
    fun runThen(id: String, params: String, then: () -> Unit) {
        scope.launch {
            try {
                val info = DocInfo.parse(withContext(Dispatchers.Default) { NativeEngine.command(id, params) })
                adopt(info)
                lastAction = commandGerman(id)
            } catch (t: Throwable) {
                lastAction = "Fehler: ${germanError(t.message ?: t.toString())}"
            }
            then()
        }
    }
    val run: (String, String) -> Unit = { id, params ->
        // Drehen, Spiegeln, Zuschneiden, Größe: die Kacheln zeigen sonst noch das alte Bild.
        runThen(id, params) { if (id.startsWith("image.") || id == "edit.undo" || id == "edit.redo") shape++ }
    }

    // Live-Vorschau für Farbkorrekturen, Blur und Text.
    val live = remember {
        LiveEdit(scope, onState = { adopt(it) }) { preview.clear(); lastAction = "Fehler: ${germanError(it.message ?: it.toString())}" }
    }

    /** [steps] anwenden; kam gerade erst eine Vorlage dazu, wird sie vorher zurückgenommen statt ergänzt. */
    fun swapFilter(steps: ((DocInfo) -> org.json.JSONArray)?, then: () -> Unit = {}) {
        if (live.busy || swapping) return
        val last = lastPreset?.takeIf { it.second == doc?.past }
        swapping = true
        scope.launch {
            try {
                if (last != null) adopt(DocInfo.parse(withContext(Dispatchers.Default) { NativeEngine.command("edit.undo", "{}") }))
                if (steps != null) live.commit({ steps(doc!!) }, then)
            } catch (t: Throwable) {
                lastAction = "Fehler: ${germanError(t.message ?: t.toString())}"
            }
            swapping = false
        }
    }

    /** Vorlage anwenden; dieselbe noch einmal antippen nimmt sie wieder weg. */
    fun applyFilter(p: Preset) {
        val d = doc ?: return
        if (presetOf(d)?.first?.id == p.id) swapFilter(if (lastPreset?.second == d.past) null else { { lookSteps(it, null) } })
        else swapFilter({ filterSteps(p, it) }) { lastPreset = p.id to (doc?.past ?: 0) }
    }

    fun applyLook(look: Look?) {
        val d = doc ?: return
        val fresh = lastPreset?.second == d.past
        if (presetOf(d) == null && look == currentLook(d)) return
        banner = look
        swapFilter(if (look == null && fresh) null else { { lookSteps(it, look) } })
    }

    fun applyPreset(p: Preset) = when (p.type) {
        PresetType.Filter -> applyFilter(p)
        PresetType.Text -> live.commit({ textSteps(p, doc!!) }) { presets = null }
        PresetType.Logo -> live.commit({ logoSteps(context, p, doc!!) }) { presets = null }
    }

    /** Malen geht direkt auf einer Pixel-Ebene, aber nicht auf der Effektebene oder dem Foto darunter: beides ist nicht (dauerhaft) zu sehen. */
    fun paintable(): Boolean {
        val d = doc ?: return false
        val a = d.active ?: return false
        val fx = fxLayer(d)
        return a.kind == "Pixel" && (fx == null || (a != fx && a != photoLayer(d)))
    }

    fun sendStroke() {
        if (strokePts.isEmpty()) return
        val pts = strokePts.joinToString(",", "[", "]") { "[${f1(it[0])},${f1(it[1])},${String.format(Locale.ROOT, "%.2f", it[2])}]" }
        strokePts.clear()
        if (doc?.active?.hasMask != true) brush.target = PaintTarget.Layer
        val params = """{"points":$pts,${brush.params()}}"""
        val onLayer = brush.target == PaintTarget.Layer
        if (!live.busy && (!onLayer || paintable())) return runThen("paint.stroke", params) { preview.clear() }
        if (onLayer && brush.eraser && drawLayer(doc) == null && !paintable()) {
            preview.clear()
            lastAction = "Fehler: Hier gibt es noch nichts Gezeichnetes. Zum Radieren an Text oder Einfügungen erst „+ Maske“ antippen."
            return
        }
        // Auf Text, Einfügungen und Farbfilter lässt sich nicht malen: auf eine eigene Ebene „Zeichnung“ ganz oben zeichnen.
        live.commit({
            val d = doc
            val draw = drawLayer(d)
            val stroke = step("paint.stroke", JSONObject(params))
            when {
                !onLayer || paintable() -> steps(stroke)
                draw != null -> steps(step("layer.select", JSONObject().put("layer", draw.id)), stroke)
                else -> steps(
                    d?.layers?.firstOrNull()?.let { step("layer.select", JSONObject().put("layer", it.id)) },
                    step("layer.new.layer", JSONObject().put("name", DRAW_LAYER)), stroke,
                )
            }
        }) { preview.clear() }
    }

    fun openWith(load: () -> Pair<String, ByteArray>) {
        state = LoadState.Loading
        scope.launch {
            state = try {
                val (name, bytes) = withContext(Dispatchers.IO) { load() }
                val r = withContext(Dispatchers.Default) { NativeEngine.open(name, bytes) }
                view.imageW = r[0].toFloat()
                view.imageH = r[1].toFloat()
                view.fit()
                doc = DocInfo.parse(withContext(Dispatchers.Default) { NativeEngine.state() })
                lastAction = ""
                effect.reset()
                thumbs.clear()
                opened++
                lastPreset = null
                presets = null
                tool = Tool.View
                tab = Tab.Filter
                currentFileName = name
                // Wiederhergestellt, bevor die Effekte im vollen Bild gerechnet waren: neu aufbauen.
                doc?.let { i -> fxLayer(i)?.takeIf { it.open }?.let { l -> live.commit({ steps(*fxSteps(doc!!, recipe(doc!!), l.preset).toTypedArray(), restoreActive(doc!!)) }) } }
                brush.size = (max(r[0], r[1]) / 80f).coerceIn(4f, 200f)
                LoadState.Done("$name · ${bytes.size / 1024} KB · ${r[2]} ms · ${NativeEngine.status()}")
            } catch (e: OutOfMemoryError) {
                LoadState.Failed("Zu wenig Arbeitsspeicher für diese Datei.")
            } catch (t: Throwable) {
                LoadState.Failed(t.message ?: t.toString())
            }
        }
    }

    fun open(uri: Uri) = openWith { displayName(context, uri) to context.contentResolver.openInputStream(uri)!!.use { it.readBytes() } }

    fun autosave() = listOf(AUTOSAVE, OLD_AUTOSAVE).map { File(context.filesDir, it) }.firstOrNull { it.exists() }
    fun restore() = openWith {
        val name = File(context.filesDir, AUTOSAVE_NAME).takeIf { it.exists() }?.readText()?.ifBlank { null } ?: "wiederhergestellt.psd"
        val file = autosave() ?: error("Es gibt keine Sicherung.")
        "${name.substringBeforeLast('.')}.${file.extension}" to file.readBytes()
    }

    // Große Dateien erst nach Rückfrage öffnen: Ebenen-PSDs brauchen ein Vielfaches ihrer Dateigröße an RAM.
    fun openChecked(uri: Uri) {
        val size = fileSize(context, uri)
        if (size > BIG_FILE_BYTES) bigFile = uri to size else open(uri)
    }

    LaunchedEffect(incoming) {
        incoming?.let {
            onIncomingTaken()
            openChecked(it)
        }
    }

    /** Oberste Ebene (außer der untersten) unter dem Bildpunkt [p]. Kurz blockierend. */
    fun layerAt(p: Offset): Long? = runCatching {
        val arr = JSONObject(NativeEngine.query("layer.pickAt", """{"x":${p.x.toInt()},"y":${p.y.toInt()},"list":true,"select":false}""")).optJSONArray("layers")
            ?: return@runCatching null
        val layers = doc?.layers ?: return@runCatching null
        val ok = layers.dropLast(1).filter { it.adjust == null && it.visible && !it.name.startsWith(FX_LAYER) }.map { it.id }.toSet()
        (0 until arr.length()).map { arr.getJSONObject(it).getLong("layer") }.firstOrNull { it in ok }
    }.getOrNull()

    /** Oberster Text unter dem Bildpunkt [p], mit etwas Rand für den Finger. */
    fun textLayerAt(p: Offset): Long? = doc?.layers?.firstOrNull { it.text != null && it.visible && it.box?.contains(p, 12f / view.scale) == true }?.id

    /** Textauswahl aufheben: das Foto (unterste Ebene) wird wieder die gewählte Ebene. */
    fun deselect() {
        doc?.layers?.lastOrNull()?.let { run("layer.select", """{"layer":${it.id}}""") }
    }

    /** Die Ebene, die auf dem Bild mit Rahmen und Griffen angefasst werden kann. */
    fun framed(): LayerItem? = doc?.active?.takeIf {
        it.box != null && ((tool == Tool.Text && it.text != null) || (tool == Tool.Move && it.text == null))
    }

    // Ebene ziehen, drehen, vergrößern: Solange der Finger liegt, bewegt sie nur der Renderer; erst danach rechnet
    // die Engine sie einmal neu (ein Rückgängig-Schritt). Text bleibt dabei Vektor.
    var move by remember { mutableStateOf<LayerMove?>(null) }
    var moveJob by remember { mutableStateOf<Job?>(null) }
    var lastMove by remember { mutableStateOf<LayerMove?>(null) }
    LaunchedEffect(tool) { lastMove?.ended?.complete(Unit) }
    val hostView = LocalView.current

    /** Zeigt die Lage der laufenden Geste. */
    fun showMove(m: LayerMove) {
        if (!m.moved) return
        when (m.lifted) {
            true -> m.matrix().let { NativeEngine.moveLift(it[0], it[1], it[2], it[3], it[4], it[5]) }
            false -> live.preview { steps(step("edit.transform", JSONObject().put("layer", m.id).put("matrix", m.matrixJson()))) }
            null -> {} // wird gerade angehoben, dann gleich
        }
    }

    fun startMove(id: Long, grip: Grip?): LayerMove {
        val info = doc!!
        val layer = info.layers.firstOrNull { it.id == id }
        val m = LayerMove(id, layer?.box ?: LayerBox(Offset(view.imageW / 2, view.imageH / 2), view.imageW, view.imageH, 0f), grip)
        val before = moveJob
        lastMove?.ended?.complete(Unit) // falls die Geste davor abgebrochen wurde
        lastMove = m
        moveJob = scope.launch {
            before?.join()
            move = m
            m.lifted = runCatching { withContext(Dispatchers.Default) { NativeEngine.lift(id, view.scale) } }.getOrDefault(false)
            showMove(m)
            m.ended.await()
            if (m.moved) {
                val change = JSONObject().put("layer", id).put("matrix", m.matrixJson()).put("coalesce", m.key)
                // Rand, Schatten und Leuchten eines Textes wachsen mit.
                val now = doc?.layers?.firstOrNull { it.id == id && it.text != null }
                val grown = if (now != null && kotlin.math.abs(m.growth - 1f) >= 0.004f) TextValues(now, info.resolution).growEffects(m.growth, m.key) else null
                if (grown == null && m.lifted == true) {
                    try {
                        adopt(DocInfo.parse(withContext(Dispatchers.Default) { NativeEngine.command("edit.transform", change.toString()) }))
                    } catch (t: Throwable) {
                        lastAction = "Fehler: ${germanError(t.message ?: t.toString())}"
                    }
                } else {
                    live.commit({ steps(step("edit.transform", change), *(0 until (grown?.length() ?: 0)).map { grown!!.getJSONObject(it) }.toTypedArray()) }).join()
                }
            }
            NativeEngine.dropLift()
            move = null
        }
        return m
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) openChecked(uri)
    }

    bigFile?.let { (uri, size) ->
        AlertDialog(
            onDismissRequest = { bigFile = null },
            title = { Text("Große Datei") },
            text = { Text("Die Datei ist ${size / (1024 * 1024)} MB groß. Mit vielen Ebenen kann das den Arbeitsspeicher sprengen und die App beenden. Trotzdem öffnen?") },
            confirmButton = { TextButton(onClick = { bigFile = null; open(uri) }) { Text("Öffnen") } },
            dismissButton = { TextButton(onClick = { bigFile = null }) { Text("Abbrechen") } },
        )
    }

    var saving by remember { mutableStateOf(false) }
    var shareWaiting by remember { mutableStateOf(false) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME && shareWaiting) {
                shareWaiting = false
                lastAction = SHARED_MSG
            }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    var quick by remember { mutableStateOf(QuickSave.load(context)) }
    fun chooseQuick(q: QuickSave) {
        quick = q
        QuickSave.store(context, q)
    }
    fun quickSave() {
        saving = true
        scope.launch {
            lastAction = try {
                withContext(Dispatchers.Default) { app.photocraft.mobile.quickSave(context, quick) }
                SAVED_MSG
            } catch (t: Throwable) {
                "Fehler beim Speichern: ${t.message ?: t}"
            }
            saving = false
        }
    }

    val discard = remember { mutableStateOf(false) }
    fun close() {
        scope.launch {
            withContext(Dispatchers.Default) { runCatching { NativeEngine.command("file.close", """{"saving":"no"}""") } }
            doc = null
            state = LoadState.Idle
            tool = Tool.View
            view.imageW = 0f
            view.imageH = 0f
        }
    }
    BackHandler(enabled = doc != null) {
        when {
            tool != Tool.View && tool != Tool.Text && tool != Tool.Move -> tool = Tool.View
            live.busy -> {}
            tool == Tool.Text && doc?.active?.text != null -> deselect()
            presets != null -> presets = null
            doc?.canUndo == true -> discard.value = true
            else -> close()
        }
    }
    if (discard.value) {
        AlertDialog(
            onDismissRequest = { discard.value = false },
            title = { Text("Zurück zur Galerie?") },
            text = { Text("Nicht gespeicherte Änderungen gehen verloren.") },
            confirmButton = { TextButton(onClick = { discard.value = false; close() }) { Text("Verwerfen") } },
            dismissButton = {
                Row {
                    TextButton(onClick = { discard.value = false }) { Text("Abbrechen") }
                    TextButton(onClick = { discard.value = false; quickSave() }) { Text("Speichern") }
                }
            },
        )
    }

    // Bild oder Logo als eigene Ebene einfügen (Smart-Objekt: bleibt beim Skalieren scharf).
    val placePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val dir = File(context.cacheDir, "place").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                    val name = displayName(context, uri).replace(Regex("[^A-Za-z0-9._ -]"), "_").ifBlank { "bild.png" }
                    File(dir, name).also { f -> context.contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it) } } }
                }
                live.commit({ steps(selectTop(doc!!), step("file.placeEmbedded", JSONObject().put("path", file.absolutePath).put("smartObject", true).put("scale", 60))) }) { tool = Tool.Move }
            } catch (t: Throwable) {
                lastAction = "Fehler: ${t.message ?: t}"
            }
        }
    }

    // Große Bilder: steht die Ansicht still, den sichtbaren Ausschnitt scharf nachladen.
    var sharpening by remember { mutableStateOf(false) }
    LaunchedEffect(doc, view.tick, live.busy, live.showing) {
        sharpening = false
        if (doc == null || live.busy || live.showing || view.imageW <= 0f) return@LaunchedEffect
        kotlinx.coroutines.delay(200)
        try {
            while (true) {
                val a = view.toDoc(Offset.Zero)
                val b = view.toDoc(Offset(view.viewW, view.viewH))
                val r = withContext(Dispatchers.Default) { NativeEngine.detail(a.x.toInt(), a.y.toInt(), b.x.toInt() + 1, b.y.toInt() + 1, view.scale) }
                sharpening = r == 1
                if (r != 1) break
                kotlinx.coroutines.delay(500)
            }
            // Pause: noch offene Effekte schon fertig rechnen, dann geht das Speichern schneller.
            kotlinx.coroutines.delay(1500)
            withContext(Dispatchers.Default) { NativeEngine.warm() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            sharpening = false // die verkleinerte Anzeige bleibt
        }
    }

    LaunchedEffect(lastAction) {
        if (lastAction.isNotEmpty()) {
            kotlinx.coroutines.delay(if (lastAction.startsWith("Fehler")) 6000 else 2500)
            lastAction = ""
        }
    }

    val d = doc
    if (d == null) {
        Box(Modifier.fillMaxSize()) {
            GalleryScreen(
                canRestore = autosave() != null,
                onOpen = { openChecked(it) },
                onPickFile = { picker.launch(arrayOf("image/*", "application/octet-stream", "*/*")) },
                onRestore = { restore() },
                message = (state as? LoadState.Failed)?.let { "Fehler: ${it.message}" },
            )
            if (state == LoadState.Loading) {
                Box(Modifier.fillMaxSize().background(Color(0x88FFFFFF)), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
        }
        return
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding()) {
        // Kopfleiste: zurück · rückgängig · wiederholen · Ebenen · herunterladen
        Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { if (d.canUndo) discard.value = true else close() }, enabled = !live.busy) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Zurück zur Galerie") }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { run("edit.undo", "{}") }, enabled = d.canUndo) { Icon(Icons.AutoMirrored.Outlined.Undo, "Rückgängig") }
            IconButton(onClick = { run("edit.redo", "{}") }, enabled = d.canRedo) { Icon(Icons.AutoMirrored.Outlined.Redo, "Wiederholen") }
            IconButton(onClick = { showLayers = true }) { Icon(Icons.Outlined.Layers, "Ebenen") }
            IconButton(onClick = { showExport = true }) { Icon(Icons.Outlined.Share, "Teilen / andere Formate") }
            DownloadButton(quick, saving, onChoose = { chooseQuick(it) }) { quickSave() }
        }
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                // Canvas: Rust zeichnet über Vulkan direkt in diese Fläche.
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        SurfaceView(ctx).apply {
                            holder.addCallback(object : SurfaceHolder.Callback {
                                override fun surfaceCreated(h: SurfaceHolder) {
                                    NativeEngine.surfaceCreated(h.surface, width, height)
                                    view.push()
                                }

                                override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hh: Int) {
                                    NativeEngine.surfaceChanged(w, hh)
                                    view.push()
                                }

                                override fun surfaceDestroyed(h: SurfaceHolder) = NativeEngine.surfaceDestroyed()
                            })
                        }
                    },
                )
                // Gesten auf einer durchsichtigen Ebene darüber (die SurfaceView würde Touch sonst selbst verbrauchen).
                Box(
                    Modifier
                        .fillMaxSize()
                        .onSizeChanged {
                            // Eingepasst bleibt eingepasst, wenn sich die Fläche ändert (Leisten unten, Drehen).
                            val wasFit = view.viewW <= 1f || kotlin.math.abs(view.scale - view.fitScale) < 1e-4f
                            view.viewW = it.width.toFloat()
                            view.viewH = it.height.toFloat()
                            if (wasFit && view.imageW > 0f) view.fit()
                        }
                        .pointerInput(Unit) {
                            // Gedrückt halten: das Bild wie beim Öffnen zeigen, bis der Finger hochgeht.
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                if (tool == Tool.Paint || tool == Tool.Crop || doc == null) return@awaitEachGesture
                                val other = withTimeoutOrNull(HOLD_MS) {
                                    while (true) {
                                        val e = awaitPointerEvent(PointerEventPass.Initial)
                                        val c = e.changes.firstOrNull { it.id == down.id }
                                        if (c == null || !c.pressed || e.changes.size > 1 || (c.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                                    }
                                    true
                                }
                                if (other != null) return@awaitEachGesture
                                comparing = true
                                NativeEngine.compare(true)
                                try {
                                    do {
                                        val e = awaitPointerEvent(PointerEventPass.Initial)
                                        e.changes.forEach { it.consume() }
                                    } while (e.changes.any { it.pressed })
                                } finally {
                                    NativeEngine.compare(false)
                                    comparing = false
                                }
                            }
                        }
                        .pointerInput(tool) {
                            // Zwei Finger: immer zoomen und verschieben. Ein Finger: je nach Werkzeug malen,
                            // Freistellrahmen ziehen oder (nach der Berührungstoleranz) verschieben.
                            val slop = viewConfiguration.touchSlop
                            val grab = 40.dp.toPx()
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                var drawing = tool == Tool.Paint && doc != null
                                var grip = CropGrip.None
                                // Knöpfe am Rahmen: unten rechts drehen und vergrößern, an den Seiten die Breite ändern.
                                val frame = framed()
                                val box = frame?.let { frameOf(view.box(it.box!!)) }
                                val handle = box?.let { gripAt(down.position, it, frame.text != null, Size(view.viewW, view.viewH)) }
                                val moving: Long? = when {
                                    doc == null -> null
                                    handle == Grip.Delete || handle == Grip.Edit -> null
                                    handle != null || box?.contains(down.position) == true -> frame?.id
                                    tool == Tool.Text -> textLayerAt(view.toDoc(down.position))
                                    tool == Tool.Move -> layerAt(view.toDoc(down.position))
                                    else -> null
                                }
                                val m = moving?.let { startMove(it, handle) }
                                // Mitten, an denen Text und Einfügungen einrasten: das Bild und die anderen Ebenen.
                                val guides = if (m == null) emptyList() else
                                    listOf(Offset(view.imageW / 2, view.imageH / 2)) + doc!!.layers.filter { it.id != moving && it.visible }.mapNotNull { it.box?.center }
                                fun follow() {
                                    if (m == null) return
                                    if (m.update(guides, 7.dp.toPx() / view.scale)) hostView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    showMove(m)
                                }
                                var moved = 0f
                                var picked = false
                                if (tool == Tool.Crop) {
                                    val tl = view.toScreen(crop.topLeft)
                                    val br = view.toScreen(crop.bottomRight)
                                    val p = down.position
                                    fun near(x: Float, y: Float) = (p - Offset(x, y)).getDistance() < grab
                                    grip = when {
                                        near(tl.x, tl.y) -> CropGrip.TL
                                        near(br.x, tl.y) -> CropGrip.TR
                                        near(tl.x, br.y) -> CropGrip.BL
                                        near(br.x, br.y) -> CropGrip.BR
                                        p.x in tl.x..br.x && p.y in tl.y..br.y -> CropGrip.Move
                                        else -> CropGrip.None
                                    }
                                }
                                fun pressure(c: PointerInputChange) = if (c.type == PointerType.Stylus) c.pressure.coerceIn(0.05f, 1f) else 1f
                                fun addPoint(screen: Offset, pr: Float) {
                                    val d = view.toDoc(screen)
                                    strokePts.add(floatArrayOf(d.x, d.y, pr))
                                    preview.add(screen)
                                }
                                if (drawing) addPoint(down.position, pressure(down))
                                var dragged = 0f
                                var panning = false
                                do {
                                    val event = awaitPointerEvent()
                                    val fingers = event.changes.count { it.pressed }
                                    if (comparing) {
                                        // Vorher-Ansicht: nichts bewegen.
                                    } else if (fingers >= 2 && moving != null) {
                                        // Zwei Finger auf einem Text: drehen, vergrößern, verschieben.
                                        m!!.drag(event.calculatePan() / view.scale)
                                        m.rotate(event.calculateRotation())
                                        m.scale(event.calculateZoom())
                                        moved = slop + 1f
                                        follow()
                                        event.changes.forEach { it.consume() }
                                    } else if (fingers >= 2) {
                                        if (drawing) {
                                            drawing = false
                                            strokePts.clear()
                                            preview.clear()
                                        }
                                        grip = CropGrip.None
                                        panning = true
                                        view.transform(event.calculateCentroid(useCurrent = true), event.calculatePan(), event.calculateZoom())
                                    } else if (fingers == 1) {
                                        val c = event.changes.first { it.pressed }
                                        if (m != null) {
                                            val step = c.positionChange()
                                            moved += step.getDistance()
                                            // Erst ab der Berührungstoleranz verschieben, sonst bleibt es ein Tipp (= bearbeiten).
                                            if (handle == Grip.Scale && box != null) {
                                                val from = c.previousPosition - box.center
                                                val to = c.position - box.center
                                                if (moved > slop && from.getDistance() > 1f && to.getDistance() > 1f) {
                                                    m.scale(to.getDistance() / from.getDistance())
                                                    var turn = Math.toDegrees((atan2(to.y, to.x) - atan2(from.y, from.x)).toDouble()).toFloat()
                                                    if (turn > 180f) turn -= 360f else if (turn < -180f) turn += 360f
                                                    m.rotate(turn)
                                                    follow()
                                                }
                                                c.consume()
                                            } else if (handle != null) {
                                                if (moved > slop) {
                                                    m.widen(step / view.scale)
                                                    follow()
                                                }
                                                c.consume()
                                            } else if (moved > slop) {
                                                if (tool == Tool.Text || tool == Tool.Move) {
                                                    if (doc?.active?.id != m.id && !picked) {
                                                        picked = true
                                                        run("layer.select", """{"layer":${m.id}}""")
                                                    }
                                                }
                                                m.drag(step / view.scale)
                                                follow()
                                                c.consume()
                                            }
                                        } else if (drawing) {
                                            c.historical.forEach { addPoint(it.position, pressure(c)) }
                                            addPoint(c.position, pressure(c))
                                            c.consume()
                                        } else if (grip != CropGrip.None) {
                                            val d = c.positionChange() / view.scale
                                            val minSide = 16f
                                            val r = crop
                                            crop = when (grip) {
                                                CropGrip.Move -> {
                                                    val dx = d.x.coerceIn(-r.left, view.imageW - r.right)
                                                    val dy = d.y.coerceIn(-r.top, view.imageH - r.bottom)
                                                    r.translate(dx, dy)
                                                }
                                                CropGrip.TL -> Rect((r.left + d.x).coerceIn(0f, r.right - minSide), (r.top + d.y).coerceIn(0f, r.bottom - minSide), r.right, r.bottom)
                                                CropGrip.TR -> Rect(r.left, (r.top + d.y).coerceIn(0f, r.bottom - minSide), (r.right + d.x).coerceIn(r.left + minSide, view.imageW), r.bottom)
                                                CropGrip.BL -> Rect((r.left + d.x).coerceIn(0f, r.right - minSide), r.top, r.right, (r.bottom + d.y).coerceIn(r.top + minSide, view.imageH))
                                                CropGrip.BR -> Rect(r.left, r.top, (r.right + d.x).coerceIn(r.left + minSide, view.imageW), (r.bottom + d.y).coerceIn(r.top + minSide, view.imageH))
                                                CropGrip.None -> r
                                            }
                                            c.consume()
                                        } else {
                                            val pan = event.calculatePan()
                                            if (!panning) {
                                                dragged += pan.getDistance()
                                                panning = dragged > slop
                                            }
                                            if (panning) view.transform(Offset.Zero, pan, 1f)
                                        }
                                    }
                                    if (panning) event.changes.forEach { if (it.positionChanged()) it.consume() }
                                } while (event.changes.any { it.pressed })
                                if (drawing) sendStroke()
                                m?.ended?.complete(Unit)
                            }
                        }
                        .pointerInput(tool) {
                            when (tool) {
                                Tool.Paint -> {}
                                Tool.Text, Tool.Move -> detectTapGestures(onTap = {
                                    val p = view.toDoc(it)
                                    val frame = framed()
                                    val box = frame?.let { f -> frameOf(view.box(f.box!!)) }
                                    val grip = box?.let { b -> gripAt(it, b, frame.text != null, Size(view.viewW, view.viewH)) }
                                    val id = if (tool == Tool.Text) textLayerAt(p) else layerAt(p)
                                    when {
                                        grip == Grip.Delete -> run("layer.delete", """{"layer":${frame.id}}""")
                                        grip == Grip.Edit -> textEdit = frame
                                        grip != null -> {}
                                        id != null && id == frame?.id -> if (tool == Tool.Text) textEdit = frame // schon gewählt: Text ändern
                                        id != null -> run("layer.select", """{"layer":$id}""")
                                        frame != null -> deselect()
                                        tool == Tool.Text -> textAt = p
                                    }
                                })
                                else -> detectTapGestures(
                                    onTap = {
                                        // Effekte mit Mittelpunkt: Tippen setzt die Mitte.
                                        val kind = effect.item?.kind
                                        val info = doc
                                        if (tab == Tab.Effect && kind?.centered == true && info != null) {
                                            val p = view.toDoc(it)
                                            effect.moveCenter(kind, info, Offset((p.x / view.imageW).coerceIn(0f, 1f), (p.y / view.imageH).coerceIn(0f, 1f)))?.let { live.commit(it) }
                                        }
                                    },
                                    onDoubleTap = { view.toggleZoom(it) },
                                )
                            }
                        },
                )
                // Vorschau des laufenden Strichs und Freistellrahmen.
                val pencil = rememberVectorPainter(Icons.Filled.Edit)
                Canvas(Modifier.fillMaxSize()) {
                    view.tick
                    // Alles außerhalb der Bildfläche abdecken (verschobene Ebenen ragen sonst sichtbar hinaus).
            if (view.imageW > 0f) {
                val tl = view.toScreen(Offset.Zero)
                val br = view.toScreen(Offset(view.imageW, view.imageH))
                val bg = CANVAS_BG
                drawRect(bg, Offset.Zero, Size(size.width, tl.y.coerceAtLeast(0f)))
                drawRect(bg, Offset(0f, br.y), Size(size.width, (size.height - br.y).coerceAtLeast(0f)))
                drawRect(bg, Offset(0f, tl.y), Size(tl.x.coerceAtLeast(0f), br.y - tl.y))
                drawRect(bg, Offset(br.x, tl.y), Size((size.width - br.x).coerceAtLeast(0f), br.y - tl.y))
            }
            val m = move
            if (!comparing && (!live.showing || m != null)) framed()?.let { l ->
                val box = if (m?.id == l.id) m.box else l.box!!
                val onScreen = view.box(box)
                if (m?.id == l.id && m.moved && !m.ended.isCompleted) drawGuides(onScreen.center, vertical = m.alignX, horizontal = m.alignY)
                drawLayerFrame(frameOf(onScreen), if (l.text != null) pencil else null)
            }
            val centered = effect.item?.kind?.takeIf { tab == Tab.Effect && it.centered }
            if (!comparing && centered != null) {
                val c = effect.center(centered, d)
                val at = view.toScreen(Offset(c.x * view.imageW, c.y * view.imageH))
                drawCircle(Color(0x66000000), 11.dp.toPx(), at, style = Stroke(4.dp.toPx()))
                drawCircle(Color.White, 11.dp.toPx(), at, style = Stroke(2.dp.toPx()))
                drawCircle(Color.White, 2.5.dp.toPx(), at)
            }
            if (preview.size > 0) {
                        val col = when {
                            brush.target == PaintTarget.Mask -> if (brush.eraser) Color.White else Color.Black
                            brush.eraser -> Color(0xFF9E9E9E)
                            else -> brush.color
                        }.copy(alpha = 0.6f * brush.opacity + 0.2f)
                        val path = Path().apply {
                            moveTo(preview[0].x, preview[0].y)
                            for (i in 1 until preview.size) lineTo(preview[i].x, preview[i].y)
                            if (preview.size == 1) lineTo(preview[0].x + 0.1f, preview[0].y)
                        }
                        drawPath(path, col, style = Stroke(width = brush.size * view.scale, cap = StrokeCap.Round, join = StrokeJoin.Round))
                    }
                    if (tool == Tool.Crop) {
                        val tl = view.toScreen(crop.topLeft)
                        val br = view.toScreen(crop.bottomRight)
                        val shade = Color(0xAA000000)
                        drawRect(shade, Offset.Zero, Size(size.width, tl.y))
                        drawRect(shade, Offset(0f, br.y), Size(size.width, size.height - br.y))
                        drawRect(shade, Offset(0f, tl.y), Size(tl.x, br.y - tl.y))
                        drawRect(shade, Offset(br.x, tl.y), Size(size.width - br.x, br.y - tl.y))
                        drawRect(Color.White, tl, Size(br.x - tl.x, br.y - tl.y), style = Stroke(2.dp.toPx()))
                        for (i in 1..2) {
                            val x = tl.x + (br.x - tl.x) * i / 3f
                            val y = tl.y + (br.y - tl.y) * i / 3f
                            drawLine(Color(0x66FFFFFF), Offset(x, tl.y), Offset(x, br.y))
                            drawLine(Color(0x66FFFFFF), Offset(tl.x, y), Offset(br.x, y))
                        }
                        listOf(tl, Offset(br.x, tl.y), Offset(tl.x, br.y), br).forEach { drawCircle(Color.White, 9.dp.toPx(), it) }
                    }
                }

            // Name des gerade gewählten Looks, mit den Effekten, die er mitbringt.
            LaunchedEffect(banner) { if (banner != null) { kotlinx.coroutines.delay(1300); banner = null } }
            androidx.compose.animation.AnimatedContent(banner, Modifier.align(Alignment.TopCenter).padding(top = 28.dp), label = "Look") { b ->
                if (b != null) Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    val soft = androidx.compose.ui.text.TextStyle(color = Color.White, shadow = androidx.compose.ui.graphics.Shadow(Color(0x99000000), Offset(0f, 2f), 10f))
                    Text(b.german, style = soft, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                    if (b.effects.isNotEmpty()) Text(b.effects, style = soft, fontSize = 14.sp)
                }
            }
            if (comparing) Box(Modifier.align(Alignment.TopCenter).padding(8.dp)) { Hint("Vorher") }
            else if (sharpening) Box(Modifier.align(Alignment.TopCenter).padding(8.dp)) { Hint("Wird scharf gerechnet …") }
            if (lastAction.startsWith("Fehler")) { // sonst nur Fehler anzeigen, keine Erfolgsmeldungen
                Box(Modifier.align(Alignment.TopCenter).padding(8.dp)) { Hint(lastAction) }
            }
            androidx.compose.animation.AnimatedVisibility(
                visible = lastAction == SAVED_MSG || lastAction == SHARED_MSG || lastAction == PRESET_MSG,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp),
                enter = androidx.compose.animation.fadeIn() + androidx.compose.animation.slideInVertically { it / 2 },
                exit = androidx.compose.animation.fadeOut(),
            ) {
                Row(
                    Modifier.background(Color(0xE6222222), androidx.compose.foundation.shape.RoundedCornerShape(50)).padding(horizontal = 18.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Outlined.CheckCircle, null, Modifier.size(20.dp), tint = Color(0xFFFFB3D1))
                    Text(when (lastAction) { SHARED_MSG -> "Bild geteilt"; PRESET_MSG -> "Vorlage gespeichert"; else -> "Bild gespeichert" }, Modifier.padding(start = 8.dp), color = Color.White, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }

        // Untere Leiste: Bedienfeld des Werkzeugs oder Werkzeugreihe, darunter die Reiter.
        Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            val text = d.active?.takeIf { it.text != null }
            when {
                tool == Tool.Paint -> PaintPanel(brush, d, maxSize = (max(d.width, d.height) / 4f).coerceIn(50f, 1000f), run = run) { tool = Tool.View }
                tool == Tool.Crop -> ToolBar("Ecken ziehen · innen verschieben") {
                    TextButton(onClick = { tool = Tool.View }) { Text("Abbrechen") }
                    TextButton(onClick = {
                        val r = crop
                        val x = r.left.roundToInt()
                        val y = r.top.roundToInt()
                        val w = (r.right.roundToInt() - x).coerceAtLeast(1)
                        val h = (r.bottom.roundToInt() - y).coerceAtLeast(1)
                        tool = Tool.View
                        run("image.crop", """{"x":$x,"y":$y,"width":$w,"height":$h}""")
                    }) { Text("Freistellen") }
                }
                tool == Tool.Text && text != null -> TextPanel(text, d, live, onLook = { look = it }, onEdit = { textEdit = text }, onSave = { presetSave = PresetType.Text to text }, onDone = { deselect() })
                presets != null -> {
                    val type = presets!!
                    // Gespeichert wird das Gewählte, sonst das Oberste dieser Art.
                    val source = when (type) {
                        PresetType.Filter -> null // steht im Filter-Raster
                        PresetType.Text -> d.layers.firstOrNull { it.text != null && it.bounds != null }
                        PresetType.Logo -> (listOfNotNull(d.active) + d.layers).firstOrNull { it.text == null && it.bounds != null }
                    }
                    PresetPanel(
                        type, selected = null, enabled = !live.busy && !swapping,
                        canSave = source != null,
                        onSave = { presetSave = type to source }, onPick = { applyPreset(it) }, onEdit = { presetEdit = it }, onDone = { presets = null },
                    )
                }
                tab == Tab.Filter -> {
                    // Kacheln nacheinander im Hintergrund rechnen; neu, wenn sich Bildform oder Vorlagen ändern.
                    LaunchedEffect(opened, shape, d.width, d.height, PresetStore.all.toList()) {
                        val jobs: List<Pair<String, (DocInfo) -> org.json.JSONArray>> =
                            listOf<Pair<String, (DocInfo) -> org.json.JSONArray>>("original" to { lookSteps(it, null) }) +
                                LOOKS.map { l -> favoriteId(l) to { i: DocInfo -> lookSteps(i, l) } } +
                                PresetStore.all.filter { it.type == PresetType.Filter }.map { p -> favoriteId(p) to { i: DocInfo -> filterSteps(p, i) } }
                        for ((id, build) in jobs) {
                            // Läuft gerade eine Änderung, passen die Ebenen kurz nicht zusammen: dann gleich noch einmal.
                            for (attempt in 1..3) {
                                while (live.busy || swapping) kotlinx.coroutines.delay(100)
                                val now = doc ?: break
                                val img = withContext(Dispatchers.Default) { runCatching { thumbnail(build(now)) }.getOrNull() }
                                if (img != null) { thumbs[id] = img; break }
                                kotlinx.coroutines.delay(200)
                            }
                        }
                    }
                    FilterPanel(
                        d, live, thumbs, enabled = !live.busy && !swapping,
                        onLook = { applyLook(it) }, onPreset = { applyPreset(it) }, onEdit = { presetEdit = it }, onSave = { presetSave = PresetType.Filter to null },
                        onFavorite = { Favorites.toggle(context, it) },
                    )
                }
                tab == Tab.Effect -> EffectPanel(d, effect, live)
                else -> ToolRow(columns = if (tab == Tab.Text) 2 else 3) {
                    when (tab) {
                        Tab.Text -> {
                            ToolItem(Icons.Outlined.TextFields, "Neuer Text") { textAt = Offset(d.width / 2f, d.height / 2f) }
                            ToolItem(Icons.Outlined.Bookmarks, "Vorlage") { presets = PresetType.Text }
                            ToolHint("Text antippen: Farbe, Rand, Schatten, Leuchten · ziehen: verschieben · Pfeil oder 2 Finger: drehen/Größe · seitliche Punkte: Breite")
                        }
                        Tab.Insert -> {
                            ToolItem(Icons.Outlined.AddPhotoAlternate, "Bild / Logo") { placePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
                            ToolItem(Icons.Outlined.Bookmarks, "Vorlage") { presets = PresetType.Logo }
                            ToolItem(Icons.Outlined.Layers, "Ebenen") { showLayers = true }
                            ToolHint("Eingefügtes ziehen: verschieben · Pfeil oder 2 Finger: drehen/Größe · seitliche Punkte: Breite")
                        }
                        Tab.Image -> {
                            ToolItem(Icons.Outlined.Crop, "Zuschneiden") {
                                crop = Rect(0f, 0f, d.width.toFloat(), d.height.toFloat())
                                tool = Tool.Crop
                            }
                            ToolItem(Icons.Outlined.Rotate90DegreesCcw, "Links") { run("image.imageRotation.90ccw", "{}") }
                            ToolItem(Icons.Outlined.Rotate90DegreesCw, "Rechts") { run("image.imageRotation.90cw", "{}") }
                            ToolItem(Icons.Outlined.Flip, "Spiegeln") { run("image.imageRotation.flipCanvasHorizontal", "{}") }
                            ToolItem(Icons.Outlined.Brush, "Pinsel") { tool = Tool.Paint }
                            ToolItem(Icons.Outlined.Straighten, "Mehr") { showImage = true }
                        }
                        else -> {}
                    }
                }
            }
            // Reiter: nur Schrift, der gewählte mit kleinem Dreieck darüber.
            Row(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 6.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                Tab.entries.forEach { t ->
                    val on = t == tab
                    Column(
                        Modifier.clip(MaterialTheme.shapes.small).clickable {
                            tab = t
                            presets = null
                            tool = when (t) { Tab.Text -> Tool.Text; Tab.Insert -> Tool.Move; else -> Tool.View }
                        }.padding(horizontal = 6.dp, vertical = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("▼", fontSize = 9.sp, color = if (on) MaterialTheme.colorScheme.primary else Color.Transparent)
                        Text(
                            t.label, fontSize = 14.sp, letterSpacing = 0.3.sp,
                            fontWeight = if (on) FontWeight.Bold else FontWeight.Medium,
                            color = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        )
                    }
                }
            }
        }
    }
    if (showLayers) LayersSheet(d, onDismiss = { showLayers = false }) { id, params ->
        // Ohne Effektebene muss das versteckte Foto wieder erscheinen.
        if (id == "layer.delete" && d.active != null && d.active == fxLayer(d)) live.commit({ steps(*fxSteps(doc!!, emptyList()).toTypedArray()) }) else run(id, params)
    }
    if (showImage) ImageSheet(d, onDismiss = { showImage = false }, onCrop = {
        crop = Rect(0f, 0f, d.width.toFloat(), d.height.toFloat())
        tool = Tool.Crop
    }, run = run)
    if (showExport) ExportSheet(quick, onQuick = { chooseQuick(it) }, onDismiss = { showExport = false }) {
        when (it) {
            "Geteilt" -> shareWaiting = true // Popup erst nach der Rückkehr aus der Teilen-Auswahl
            "In Galerie gespeichert", "Gespeichert" -> lastAction = SAVED_MSG
            else -> lastAction = it
        }
    }
    textAt?.let { at ->
        TextInputDialog("Neuer Text", "", onDismiss = { textAt = null }) { t ->
            textAt = null
            // So groß, dass die längste Zeile ungefähr ins Bild passt.
            val longest = t.lines().maxOf { it.length }.coerceAtLeast(1)
            val px = min(d.height / 10f, d.width * 0.9f / (longest * 0.6f)).coerceAtLeast(8f)
            val p = JSONObject().put("x", at.x.toDouble()).put("y", at.y.toDouble()).put("text", t).put("align", "center")
                .put("size", (px * 72f / d.resolution).toDouble()).put("color", look.color.hex())
                .put("fauxBold", look.bold).put("fauxItalic", look.italic).put("underline", look.underline).put("strikethrough", look.strike)
            look.font?.let { p.put("font", it) }
            live.commit({ steps(selectTop(doc!!), step("type.create", p)) })
        }
    }
    presetSave?.let { (type, layer) ->
        val parts = remember(type) { if (type == PresetType.Filter) filterParts(d) else emptyList() }
        val suggestion = when (type) {
            PresetType.Filter -> generateSequence(1) { it + 1 }.map { "Mein Filter $it" }.first { PresetStore.find(type, it) == null }
            PresetType.Text -> layer?.text?.optString("text").orEmpty().trim().lineSequence().first().take(24)
            PresetType.Logo -> layer?.name.orEmpty().substringBeforeLast('.').take(24)
        }
        SavePresetDialog(type, suggestion, parts, onDismiss = { presetSave = null }) { name, chosen ->
            presetSave = null
            scope.launch {
                lastAction = try {
                    val data = when (type) {
                        PresetType.Filter -> filterData(chosen)
                        PresetType.Text -> textData(layer!!, d)
                        PresetType.Logo -> withContext(Dispatchers.Default) { logoData(context, layer!!, d) }
                    }
                    PresetStore.put(context, type, name, data)
                    PRESET_MSG
                } catch (t: Throwable) {
                    "Fehler: ${t.message ?: t}"
                }
            }
        }
    }
    presetEdit?.let { p ->
        fun change(block: () -> Unit) {
            presetEdit = null
            runCatching(block).onFailure { lastAction = "Fehler: ${it.message ?: it}" }
        }
        EditPresetDialog(p, onDismiss = { presetEdit = null }, onRename = { n -> change { PresetStore.rename(context, p, n) } }, onDelete = { change { PresetStore.delete(context, p) } })
    }
    textEdit?.let { layer ->
        TextInputDialog("Text ändern", layer.text?.optString("text") ?: "", onDismiss = { textEdit = null }) { t ->
            textEdit = null
            run("type.edit", JSONObject().put("layer", layer.id).put("text", t).toString())
        }
    }
}

/** Werkzeuge ohne Kästen, in Reihen zu [columns] Stück: alles ist ohne seitliches Scrollen zu sehen. */
@Composable
private fun ToolRow(columns: Int, content: @Composable RowScope.() -> Unit) {
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        maxItemsInEachRow = columns,
        content = { content() },
    )
}

@Composable
private fun RowScope.ToolItem(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(
        Modifier.weight(1f).clip(MaterialTheme.shapes.medium).clickable(onClick = onClick).padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, Modifier.size(28.dp))
        Text(label, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ToolHint(text: String) {
    Text(text, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Häufige Engine-Meldungen auf Deutsch; unbekannte bleiben, wie sie sind. */
private fun germanError(msg: String) = when {
    "target layer is hidden" in msg -> "Die gewählte Ebene ist ausgeblendet."
    "is locked" in msg -> "Die gewählte Ebene ist gesperrt."
    "not directly editable" in msg || "rasterize" in msg.lowercase() -> "Auf dieser Ebene kann nicht gemalt werden (Text-, Form- oder Korrekturebene)."
    "no layer mask" in msg.lowercase() -> "Die Ebene hat keine Maske."
    else -> msg
}

@Composable
private fun ToolBar(hint: String, buttons: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer, MaterialTheme.shapes.medium).padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(hint, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        buttons()
    }
}

private fun commandGerman(id: String) = when (id) {
    "edit.undo" -> "Rückgängig"
    "edit.redo" -> "Wiederholt"
    "layer.setProps" -> "Ebene geändert"
    "layer.select" -> "Ebene gewählt"
    "layer.new.layer" -> "Neue Ebene"
    "layer.delete" -> "Ebene gelöscht"
    "layer.arrange.bringForward" -> "Nach oben"
    "layer.arrange.sendBackward" -> "Nach unten"
    "paint.stroke" -> "Strich"
    "image.crop" -> "Freigestellt"
    "image.imageSize" -> "Größe geändert"
    "image.rotation.arbitrary", "image.imageRotation.90cw", "image.imageRotation.90ccw", "image.imageRotation.180" -> "Gedreht"
    "image.imageRotation.flipCanvasHorizontal", "image.imageRotation.flipCanvasVertical" -> "Gespiegelt"
    "layer.setAdjustment" -> "Korrektur geändert"
    "layer.layerMask.revealAll" -> "Maske hinzugefügt"
    "type.create" -> "Text erstellt"
    "type.edit" -> "Text geändert"
    "layer.translate", "edit.transform" -> "Verschoben"
    else -> if (id.startsWith("layer.newAdjustmentLayer.")) "Korrekturebene" else id
}

@Composable
private fun Hint(text: String, color: Color = Color.White) {
    Text(
        text,
        color = color,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.background(Color(0x99000000), MaterialTheme.shapes.small).padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

/** Automatische Sicherung beim Verlassen der App (siehe MainActivity.onStop). */
/** Eigenes Format der Engine: öffnet auch sehr große Bilder sparsam (PSD bräuchte bei 150 Megapixeln über 5 GB). */
private const val AUTOSAVE = "autosave.pcraft"

/** So hieß sie bis 1.5.0. */
private const val OLD_AUTOSAVE = "autosave.psd"
private const val AUTOSAVE_NAME = "autosave.name"

/** Dateiname des offenen Dokuments, für die automatische Sicherung. */
private var currentFileName = "bild"

/** Ab dieser Dateigröße fragt die App vor dem Öffnen nach. */
private const val BIG_FILE_BYTES = 200L * 1024 * 1024

private fun fileSize(context: android.content.Context, uri: Uri): Long =
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
        } ?: -1L
    }.getOrDefault(-1L)

private fun displayName(context: android.content.Context, uri: Uri): String =
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    } ?: uri.lastPathSegment ?: "bild"
