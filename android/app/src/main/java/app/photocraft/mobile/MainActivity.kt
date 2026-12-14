package app.photocraft.mobile

import android.app.ActivityManager
import android.content.Intent
import java.io.File
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.darkColorScheme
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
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
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.positionChange
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.max
import kotlin.math.min

class MainActivity : ComponentActivity() {
    /** Bild aus „Öffnen mit“/„Teilen an“, das der Editor noch laden soll. */
    private var incoming by mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        NativeEngine.init(filesDir.absolutePath, cacheDir.absolutePath, memoryLimitMb())
        if (savedInstanceState == null) incoming = intentUri(intent)
        val ctx = applicationContext
        Thread { runCatching { FontStore.loadAll(ctx) } }.start() // eigene Schriften für Textebenen
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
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
                val tmp = File(dir, "autosave.tmp.psd").apply { delete() }
                NativeEngine.query("file.saveACopy", JSONObject().put("path", tmp.absolutePath).toString())
                if (tmp.length() > 0) {
                    File(dir, AUTOSAVE_NAME).writeText(currentFileName)
                    tmp.renameTo(File(dir, AUTOSAVE))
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

    fun push() {
        NativeEngine.setView(scale, ox, oy)
        tick++
    }
}

/** Zustand beim Ziehen einer Ebene (nicht Compose-State: ändert sich pro Fingerbewegung). */
private class Mover {
    var pending = Offset.Zero
    var busy = false
    var key = ""
    var rotation = 0f
    var scale = 1f
}

private enum class Tool { View, Crop, Paint, Text }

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
    var showAdjust by remember { mutableStateOf(false) }
    var lastAction by remember { mutableStateOf("") }
    var tool by remember { mutableStateOf(Tool.View) }
    val brush = remember { BrushState() }
    // Laufender Strich: Bildschirmpunkte für die Vorschau, Bildpunkte mit Druck für die Engine.
    val preview = remember { mutableStateListOf<Offset>() }
    val strokePts = remember { ArrayList<FloatArray>() }
    var crop by remember { mutableStateOf(Rect.Zero) }
    var textAt by remember { mutableStateOf<Offset?>(null) }
    var textEdit by remember { mutableStateOf<Pair<Long, TextSpec>?>(null) }
    var lastText by remember { mutableStateOf(TextSpec("", 0f, Color.White, null, 1f)) }
    var fileName by remember { mutableStateOf("bild") }
    var showExport by remember { mutableStateOf(false) }
    var bigFile by remember { mutableStateOf<Pair<Uri, Long>?>(null) }

    fun adopt(info: DocInfo) {
        doc = info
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
                lastAction = "${commandGerman(id)} · ${info.renderMs} ms"
            } catch (t: Throwable) {
                lastAction = "Fehler: ${germanError(t.message ?: t.toString())}"
            }
            then()
        }
    }
    val run: (String, String) -> Unit = { id, params -> runThen(id, params) {} }

    fun sendStroke() {
        if (strokePts.isEmpty()) return
        val pts = strokePts.joinToString(",", "[", "]") { "[${f1(it[0])},${f1(it[1])},${String.format(Locale.ROOT, "%.2f", it[2])}]" }
        strokePts.clear()
        runThen("paint.stroke", """{"points":$pts,${brush.params()}}""") { preview.clear() }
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
                tool = Tool.View
                fileName = name.substringBeforeLast('.').ifBlank { "bild" }
                currentFileName = name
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

    val autosave = remember { File(context.filesDir, AUTOSAVE).takeIf { it.exists() } }
    fun restore() = openWith {
        val name = File(context.filesDir, AUTOSAVE_NAME).takeIf { it.exists() }?.readText()?.ifBlank { null } ?: "wiederhergestellt.psd"
        "${name.substringBeforeLast('.')}.psd" to File(context.filesDir, AUTOSAVE).readBytes()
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

    /** Oberste Textebene unter dem Bildpunkt [p], sonst null. Kurz blockierend. */
    fun textLayerAt(p: Offset): Long? = runCatching {
        val arr = JSONObject(NativeEngine.query("layer.pickAt", """{"x":${p.x.toInt()},"y":${p.y.toInt()},"list":true,"select":false}""")).optJSONArray("layers")
            ?: return@runCatching null
        val texts = doc?.layers?.filter { it.kind == "Type" }?.map { it.id }?.toSet() ?: emptySet()
        (0 until arr.length()).map { arr.getJSONObject(it).getLong("layer") }.firstOrNull { it in texts }
    }.getOrNull()

    /** Öffnet den Bearbeiten-Dialog für die Textebene [id] (und wählt sie aus). */
    fun editText(id: Long) {
        scope.launch {
            try {
                if (doc?.active?.id != id) adopt(DocInfo.parse(withContext(Dispatchers.Default) { NativeEngine.command("layer.select", """{"layer":$id}""") }))
                val d = doc ?: return@launch
                val layer = d.layers.firstOrNull { it.id == id } ?: return@launch
                val info = JSONObject(withContext(Dispatchers.Default) { NativeEngine.query("type.info", """{"layer":$id}""") })
                val pt = findNumber(info, "size_pt") ?: 48f
                textEdit = id to TextSpec(info.optString("text"), pt * d.resolution / 72f, lastText.color, findString(info, "font_family"), layer.opacity / 100f,
                    findBool(info, "faux_bold"), findBool(info, "faux_italic"), findBool(info, "underline"), findBool(info, "strikethrough"))
            } catch (t: Throwable) {
                lastAction = "Fehler: ${t.message ?: t}"
            }
        }
    }

    // Text ziehen, drehen, skalieren: Änderungen sammeln und nacheinander senden; ein gemeinsamer
    // coalesce-Schlüssel macht die ganze Geste zu einem Rückgängig-Schritt. Text bleibt dabei Vektor.
    val mover = remember { Mover() }
    fun pumpMove(id: Long) {
        if (mover.busy) return
        val ix = mover.pending.x.toInt()
        val iy = mover.pending.y.toInt()
        val rot = mover.rotation
        val sc = mover.scale
        val turn = kotlin.math.abs(rot) >= 0.3f
        val grow = kotlin.math.abs(sc - 1f) >= 0.004f
        if (ix == 0 && iy == 0 && !turn && !grow) return
        mover.pending -= Offset(ix.toFloat(), iy.toFloat())
        val params = StringBuilder("""{"layer":$id,"dx":$ix,"dy":$iy,"coalesce":"${mover.key}"""")
        if (turn) { params.append(""","rotate":$rot"""); mover.rotation = 0f }
        if (grow) { params.append(""","scaleX":${sc * 100f},"scaleY":${sc * 100f}"""); mover.scale = 1f }
        params.append("}")
        mover.busy = true
        runThen("edit.transform", params.toString()) {
            mover.busy = false
            pumpMove(id)
        }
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

    Box(Modifier.fillMaxSize()) {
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
                    view.viewW = it.width.toFloat()
                    view.viewH = it.height.toFloat()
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
                        val moving: Long? = if (tool == Tool.Text && doc != null) textLayerAt(view.toDoc(down.position)) else null
                        if (moving != null) {
                            mover.key = "drag-${System.nanoTime()}"
                            mover.pending = Offset.Zero
                            mover.rotation = 0f
                            mover.scale = 1f
                        }
                        var moved = 0f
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
                            if (fingers >= 2 && moving != null) {
                                // Zwei Finger auf einem Text: drehen, vergrößern, verschieben.
                                mover.pending += event.calculatePan() / view.scale
                                mover.rotation += event.calculateRotation()
                                mover.scale *= event.calculateZoom()
                                moved = slop + 1f
                                pumpMove(moving)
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
                                val mv = moving
                                if (mv != null) {
                                    val step = c.positionChange()
                                    moved += step.getDistance()
                                    // Erst ab der Berührungstoleranz verschieben, sonst bleibt es ein Tipp (= bearbeiten).
                                    if (moved > slop) {
                                        mover.pending += step / view.scale
                                        pumpMove(mv)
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
                    }
                }
                .pointerInput(tool) {
                    when (tool) {
                        Tool.Paint -> {}
                        Tool.Text -> detectTapGestures(onTap = {
                            val p = view.toDoc(it)
                            val id = textLayerAt(p)
                            if (id != null) editText(id) else textAt = p
                        })
                        else -> detectTapGestures(onDoubleTap = { view.toggleZoom(it) })
                    }
                },
        )
        // Vorschau des laufenden Strichs und Freistellrahmen.
        Canvas(Modifier.fillMaxSize()) {
            view.tick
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

        Column(
            Modifier.fillMaxWidth().safeDrawingPadding().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (tool == Tool.View) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { picker.launch(arrayOf("image/*", "application/octet-stream", "*/*")) }, Modifier.weight(1f)) {
                        Text("Öffnen")
                    }
                    if (doc != null) Button(onClick = { showExport = true }, Modifier.weight(1f)) { Text("Exportieren") }
                }
            }
            if (state == LoadState.Idle && autosave != null) {
                OutlinedButton(onClick = { restore() }, Modifier.fillMaxWidth()) {
                    Text("Letzte Bearbeitung wiederherstellen")
                }
            }
            when (val s = state) {
                LoadState.Idle -> Hint("Bild oder PSD öffnen · Ein Finger: verschieben · Zwei Finger: zoomen · Doppeltipp: einpassen")
                LoadState.Loading -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                is LoadState.Done -> if (tool == Tool.View) Hint((doc?.let { "${it.width}×${it.height} px · " } ?: "") + s.info)
                is LoadState.Failed -> Hint("Fehler: ${s.message}", MaterialTheme.colorScheme.error)
            }
            if (lastAction.isNotEmpty()) Hint(lastAction)
        }

        // Untere Leiste: Werkzeug-Bedienfeld, Werkzeuge, Rückgängig/Wiederholen/Ebenen.
        doc?.let { d ->
            Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().safeDrawingPadding().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (tool) {
                    Tool.Paint -> PaintPanel(brush, d, maxSize = (max(d.width, d.height) / 4f).coerceIn(50f, 1000f), run = run) { tool = Tool.View }
                    Tool.Crop -> ToolBar("Ecken ziehen · innen verschieben") {
                        TextButton(onClick = { tool = Tool.View }) { Text("Abbrechen") }
                        Button(onClick = {
                            val r = crop
                            val x = r.left.roundToInt()
                            val y = r.top.roundToInt()
                            val w = (r.right.roundToInt() - x).coerceAtLeast(1)
                            val h = (r.bottom.roundToInt() - y).coerceAtLeast(1)
                            tool = Tool.View
                            run("image.crop", """{"x":$x,"y":$y,"width":$w,"height":$h}""")
                        }) { Text("Freistellen") }
                    }
                    Tool.Text -> ToolBar("Leer tippen: neu · Text tippen: ändern · ziehen: verschieben · 2 Finger: drehen/Größe") {
                        TextButton(onClick = { tool = Tool.View }) { Text("Fertig") }
                    }
                    Tool.View -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilledTonalButton(onClick = { showImage = true }, Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) { Text("Bild") }
                        FilledTonalButton(onClick = { showAdjust = true }, Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) { Text("Korrektur") }
                        FilledTonalButton(onClick = { tool = Tool.Paint }, Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) { Text("Pinsel") }
                        FilledTonalButton(onClick = { tool = Tool.Text }, Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) { Text("Text") }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { run("edit.undo", "{}") }, enabled = d.canUndo, modifier = Modifier.weight(1f)) { Text("↶ Zurück") }
                    FilledTonalButton(onClick = { run("edit.redo", "{}") }, enabled = d.canRedo, modifier = Modifier.weight(1f)) { Text("↷ Vor") }
                    Button(onClick = { showLayers = true }, modifier = Modifier.weight(1f)) { Text("Ebenen") }
                }
            }
            if (showLayers) LayersSheet(d, onDismiss = { showLayers = false }, run = run)
            if (showImage) ImageSheet(d, onDismiss = { showImage = false }, onCrop = {
                crop = Rect(0f, 0f, d.width.toFloat(), d.height.toFloat())
                tool = Tool.Crop
            }, run = run)
            if (showAdjust) AdjustSheet(d, onDismiss = { showAdjust = false }, run = run)
            if (showExport) ExportSheet(fileName, onDismiss = { showExport = false }) { lastAction = it }
            val maxText = (max(d.width, d.height) / 2f).coerceAtLeast(64f)
            fun runs(t: TextSpec): String {
                val r = JSONObject().put("start", 0).put("end", t.text.length).put("size", (t.sizePx * 72f / d.resolution).toDouble()).put("color", t.color.hex())
                t.font?.let { r.put("font", it) }
                r.put("fauxBold", t.bold).put("fauxItalic", t.italic).put("underline", t.underline).put("strikethrough", t.strike)
                return r.toString()
            }
            textAt?.let { at ->
                TextDialog("Neuer Text", lastText.copy(text = "", sizePx = (d.height / 10f).coerceIn(12f, maxText)), maxText, onDismiss = { textAt = null }) { t ->
                    textAt = null
                    lastText = t
                    val p = JSONObject(runs(t)).apply { remove("start"); remove("end") }
                        .put("x", at.x.toDouble()).put("y", at.y.toDouble()).put("text", t.text)
                    runThen("type.create", p.toString()) {
                        val id = doc?.active?.id
                        if (id != null && t.opacity < 0.995f) run("layer.setProps", """{"layer":$id,"opacity":${t.opacity}}""")
                    }
                }
            }
            textEdit?.let { (id, old) ->
                TextDialog("Text bearbeiten", old.copy(sizePx = old.sizePx.coerceIn(8f, maxText)), maxText, onDismiss = { textEdit = null }) { t ->
                    textEdit = null
                    lastText = t
                    runThen("type.edit", """{"layer":$id,"text":${JSONObject.quote(t.text)},"runs":[${runs(t)}]}""") {
                        if (kotlin.math.abs(t.opacity - old.opacity) > 0.005f) run("layer.setProps", """{"layer":$id,"opacity":${t.opacity}}""")
                    }
                }
            }
        }
    }
}

/** Häufige Engine-Meldungen auf Deutsch; unbekannte bleiben, wie sie sind. */
private fun germanError(msg: String) = when {
    "target layer is hidden" in msg -> "Die gewählte Ebene ist ausgeblendet."
    "is locked" in msg -> "Die gewählte Ebene ist gesperrt."
    "not directly editable" in msg || "rasterize" in msg.lowercase() -> "Auf dieser Ebene kann nicht gemalt werden (Text-, Form- oder Korrekturebene)."
    "no layer mask" in msg.lowercase() -> "Die Ebene hat keine Maske."
    else -> msg
}

/** Erster Zahlenwert unter [key] in `type.info` (z. B. `size_pt` des ersten Abschnitts). */
private fun findNumber(o: Any?, key: String): Float? = when (o) {
    is JSONObject -> if (o.opt(key) is Number) o.getDouble(key).toFloat() else o.keys().asSequence().firstNotNullOfOrNull { findNumber(o.opt(it), key) }
    is JSONArray -> (0 until o.length()).firstNotNullOfOrNull { findNumber(o.opt(it), key) }
    else -> null
}

/** Erster nicht leerer Text unter [key] in `type.info` (z. B. `font_family`). */
private fun findBool(o: Any?, key: String): Boolean = when (o) {
    is JSONObject -> (o.opt(key) as? Boolean) ?: o.keys().asSequence().any { findBool(o.opt(it), key) }
    is JSONArray -> (0 until o.length()).any { findBool(o.opt(it), key) }
    else -> false
}

private fun findString(o: Any?, key: String): String? = when (o) {
    is JSONObject -> (o.opt(key) as? String)?.ifBlank { null } ?: o.keys().asSequence().firstNotNullOfOrNull { findString(o.opt(it), key) }
    is JSONArray -> (0 until o.length()).firstNotNullOfOrNull { findString(o.opt(it), key) }
    else -> null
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
private const val AUTOSAVE = "autosave.psd"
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
