package app.photocraft.mobile

import android.app.ActivityManager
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
import kotlin.math.max
import kotlin.math.min

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        NativeEngine.init(filesDir.absolutePath, cacheDir.absolutePath, memoryLimitMb())
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) { EditorScreen() }
            }
        }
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

    fun push() = NativeEngine.setView(scale, ox, oy)
}

private sealed interface LoadState {
    data object Idle : LoadState
    data object Loading : LoadState
    data class Done(val info: String) : LoadState
    data class Failed(val message: String) : LoadState
}

@Composable
private fun EditorScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val view = remember { CanvasView() }
    var state by remember { mutableStateOf<LoadState>(LoadState.Idle) }
    var doc by remember { mutableStateOf<DocInfo?>(null) }
    var showLayers by remember { mutableStateOf(false) }
    var lastAction by remember { mutableStateOf("") }

    // Engine-Befehl auf einem Hintergrund-Thread; danach Ebenen und Rückgängig-Zustand aktualisieren.
    val run: (String, String) -> Unit = { id, params ->
        scope.launch {
            try {
                val info = DocInfo.parse(withContext(Dispatchers.Default) { NativeEngine.command(id, params) })
                doc = info
                lastAction = "${commandGerman(id)} · ${info.renderMs} ms"
            } catch (t: Throwable) {
                lastAction = "Fehler: ${t.message ?: t}"
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        state = LoadState.Loading
        scope.launch {
            state = try {
                val (name, bytes) = withContext(Dispatchers.IO) {
                    displayName(context, uri) to context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                }
                val r = withContext(Dispatchers.Default) { NativeEngine.open(name, bytes) }
                view.imageW = r[0].toFloat()
                view.imageH = r[1].toFloat()
                view.fit()
                doc = DocInfo.parse(withContext(Dispatchers.Default) { NativeEngine.state() })
                lastAction = ""
                LoadState.Done("$name · ${r[0]}×${r[1]} px · ${bytes.size / 1024} KB · ${r[2]} ms · ${NativeEngine.status()}")
            } catch (t: Throwable) {
                LoadState.Failed(t.message ?: t.toString())
            }
        }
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
                .pointerInput(Unit) {
                    // Zwei Finger: zoomen und verschieben. Ein Finger: verschieben, sobald er sich über die
                    // Berührungstoleranz hinaus bewegt (sonst bleibt es ein Tipp/Doppeltipp).
                    // Später, mit Malwerkzeug, gehört ein Finger dem Werkzeug.
                    val slop = viewConfiguration.touchSlop
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        var dragged = 0f
                        var panning = false
                        do {
                            val event = awaitPointerEvent()
                            val fingers = event.changes.count { it.pressed }
                            if (fingers >= 2) {
                                panning = true
                                view.transform(event.calculateCentroid(useCurrent = true), event.calculatePan(), event.calculateZoom())
                            } else if (fingers == 1) {
                                val pan = event.calculatePan()
                                if (!panning) {
                                    dragged += pan.getDistance()
                                    panning = dragged > slop
                                }
                                if (panning) view.transform(Offset.Zero, pan, 1f)
                            }
                            if (panning) event.changes.forEach { if (it.positionChanged()) it.consume() }
                        } while (event.changes.any { it.pressed })
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures(onDoubleTap = { view.toggleZoom(it) })
                },
        )

        Column(
            Modifier.fillMaxWidth().safeDrawingPadding().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(onClick = { picker.launch(arrayOf("image/*", "application/octet-stream", "*/*")) }, Modifier.fillMaxWidth()) {
                Text("Bild oder PSD öffnen")
            }
            when (val s = state) {
                LoadState.Idle -> Hint("Ein Finger: verschieben · Zwei Finger: zoomen · Doppeltipp: einpassen")
                LoadState.Loading -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                is LoadState.Done -> Hint(s.info)
                is LoadState.Failed -> Hint("Fehler: ${s.message}", MaterialTheme.colorScheme.error)
            }
            if (lastAction.isNotEmpty()) Hint(lastAction)
        }

        // Untere Leiste: Rückgängig, Wiederholen, Ebenen.
        doc?.let { d ->
            Row(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().safeDrawingPadding().padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(onClick = { run("edit.undo", "{}") }, enabled = d.canUndo, modifier = Modifier.weight(1f)) { Text("↶ Zurück") }
                FilledTonalButton(onClick = { run("edit.redo", "{}") }, enabled = d.canRedo, modifier = Modifier.weight(1f)) { Text("↷ Vor") }
                Button(onClick = { showLayers = true }, modifier = Modifier.weight(1f)) { Text("Ebenen") }
            }
            if (showLayers) LayersSheet(d, onDismiss = { showLayers = false }, run = run)
        }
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
    else -> id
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

private fun displayName(context: android.content.Context, uri: Uri): String =
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    } ?: uri.lastPathSegment ?: "bild"
