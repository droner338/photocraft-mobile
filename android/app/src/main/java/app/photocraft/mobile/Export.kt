package app.photocraft.mobile

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

enum class ExportFormat(val ext: String, val mime: String, val label: String) {
    Jpg("jpg", "image/jpeg", "JPG"),
    Png("png", "image/png", "PNG"),
    Psd("psd", "image/vnd.adobe.photoshop", "PSD (mit Ebenen)"),
}

/** Was der Download-Knopf speichert; `mode` versteht [NativeEngine.export]. Durchsichtige Bilder werden immer ein PNG in voller Größe. */
enum class QuickSave(val mode: String, val quality: Int, val label: String, val hint: String) {
    Compact("compact", 12, "Kompakt", "Kleine Datei, bis 9 Megapixel, höchste JPG-Qualität"),
    Full("photo", 11, "Volle Auflösung", "So groß wie das Original, größere Datei");

    companion object {
        private fun prefs(context: Context) = context.getSharedPreferences("einstellungen", Context.MODE_PRIVATE)

        /** Gemerkte Wahl; anfangs [Compact]. */
        fun load(context: Context) = entries.firstOrNull { it.mode == prefs(context).getString("download", null) } ?: Compact

        fun store(context: Context, choice: QuickSave) = prefs(context).edit().putString("download", choice.mode).apply()
    }
}

/** Eindeutiger Name für jede gespeicherte Kopie, damit sie nie wie das Original heißt. */
private fun copyName(now: Date = Date()) = "PhotoCraft_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(now)

/**
 * Schreibt das fertige Bild in die offene Datei. Es bekommt das heutige Datum: Mit dem des Ursprungsbilds
 * würde die Galerie die Kopie bei den alten Bildern einsortieren. Mit `quick` nur, wenn JPG das Bild ohne Verlust von
 * Durchsichtigkeit fassen kann; sonst kommt `false` und die Datei bleibt leer.
 */
private fun exportTo(out: ParcelFileDescriptor, format: ExportFormat, quality: Int, quick: QuickSave? = null, now: Date = Date()): Boolean {
    val zone = SimpleDateFormat("XXX", Locale.ROOT).format(now).let { if (it == "Z") "+00:00" else it }
    return NativeEngine.export(out.fd, quick?.mode ?: format.ext, quality, SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.ROOT).format(now), zone)
}

/** Schreibt das Dokument in den Cache und gibt die Datei zurück. Blockiert. */
private fun exportToCache(context: Context, format: ExportFormat, quality: Int): File {
    val dir = File(context.cacheDir, "export").apply { mkdirs() }
    dir.listFiles()?.forEach { it.delete() } // nur unsere eigenen, alten Exporte
    val file = File(dir, "${copyName()}.${format.ext}")
    if (format == ExportFormat.Psd) NativeEngine.query("file.saveACopy", JSONObject().put("path", file.absolutePath).toString())
    else ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_WRITE_ONLY).use { exportTo(it, format, quality) }
    check(file.exists() && file.length() > 0) { "Export hat keine Datei geschrieben" }
    return file
}

private fun shareFile(context: Context, file: File, format: ExportFormat) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = format.mime
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = android.content.ClipData.newRawUri(file.name, uri) // Vorschaubild in der Teilen-Auswahl
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(send, "Bild teilen").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

/** Legt das Bild als neue Datei unter „Bilder/PhotoCraft“ ab; vorhandene Bilder bleiben unberührt (ohne Speicherberechtigung, ab Android 10). `quick` siehe [exportTo]. Blockiert. */
private fun saveToGallery(context: Context, format: ExportFormat, quality: Int, quick: QuickSave? = null): Boolean {
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "${copyName()}.${format.ext}")
        put(MediaStore.Images.Media.MIME_TYPE, format.mime)
        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/PhotoCraft")
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val resolver = context.contentResolver
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("Galerie nicht erreichbar")
    try {
        val written = (resolver.openFileDescriptor(uri, "w") ?: error("Galerie nicht erreichbar")).use { exportTo(it, format, quality, quick) }
        if (!written) {
            resolver.delete(uri, null, null) // nur der eben angelegte, leere Eintrag
            return false
        }
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return true
    } catch (t: Throwable) {
        resolver.delete(uri, null, null)
        throw t
    }
}

/** Download-Knopf: aktuelles Bild ohne Rückfrage unter „Bilder/PhotoCraft“ speichern, als JPG oder, wenn es durchsichtige Stellen hat, als PNG. Blockiert. */
fun quickSave(context: Context, choice: QuickSave) {
    if (!saveToGallery(context, ExportFormat.Jpg, choice.quality, choice)) saveToGallery(context, ExportFormat.Png, 12)
}

/** Download-Knopf: antippen speichert sofort, gedrückt halten wechselt, was er speichert. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DownloadButton(choice: QuickSave, saving: Boolean, onChoose: (QuickSave) -> Unit, onSave: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box(
        Modifier.size(48.dp).clip(CircleShape).combinedClickable(
            enabled = !saving, role = Role.Button,
            onLongClickLabel = "Größe wählen", onLongClick = { menu = true }, onClick = onSave,
        ),
        contentAlignment = Alignment.Center,
    ) {
        if (saving) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        else Icon(Icons.Outlined.FileDownload, "In Galerie speichern")
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            Text("Download-Knopf speichert", Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.labelLarge)
            QuickSave.entries.forEach { q ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(q.label)
                            Text(q.hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    leadingIcon = { RadioButton(selected = q == choice, onClick = null) },
                    onClick = { menu = false; onChoose(q) },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExportSheet(quick: QuickSave, onQuick: (QuickSave) -> Unit, onDismiss: () -> Unit, onResult: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var format by rememberSaveable { mutableStateOf(ExportFormat.Jpg) }
    var quality by remember { mutableFloatStateOf(QuickSave.Full.quality.toFloat()) }
    var busy by remember { mutableStateOf(false) }

    fun whileBusy(action: String, block: suspend () -> Unit) {
        busy = true
        scope.launch {
            try {
                block()
                onResult(action)
                onDismiss()
            } catch (t: Throwable) {
                onResult("Fehler beim Export: ${t.message ?: t}")
            }
            busy = false
        }
    }

    fun withExport(action: String, block: suspend (File) -> Unit) = whileBusy(action) {
        block(withContext(Dispatchers.Default) { exportToCache(context, format, quality.roundToInt()) })
    }

    val saveAs = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri: Uri? ->
        if (uri != null) withExport("Gespeichert") { file ->
            withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } } }
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).navigationBarsPadding().padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Exportieren", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ExportFormat.entries.forEach { f -> FilterChip(selected = format == f, onClick = { format = f }, label = { Text(f.label) }) }
            }
            if (format == ExportFormat.Jpg) {
                LabeledSlider("Qualität", quality, 1f..12f, { "${it.roundToInt()} / 12" }, onChange = { quality = it }) { quality = it }
            }
            Text(
                when (format) {
                    ExportFormat.Jpg -> "Kleine Datei, ohne Transparenz und Ebenen."
                    ExportFormat.Png -> "Verlustfrei, mit Transparenz, ohne Ebenen. Bei Fotos sehr große Dateien."
                    ExportFormat.Psd -> "Alle Ebenen, Masken, Texte und Korrekturen bleiben erhalten."
                },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { withExport("Geteilt") { shareFile(context, it, format) } }, enabled = !busy, modifier = Modifier.weight(1f)) { Text("Teilen") }
                if (format != ExportFormat.Psd) {
                    OutlinedButton(onClick = { whileBusy("In Galerie gespeichert") { withContext(Dispatchers.Default) { saveToGallery(context, format, quality.roundToInt()) } } }, enabled = !busy, modifier = Modifier.weight(1f)) {
                        Text("In Galerie")
                    }
                }
            }
            OutlinedButton(onClick = { saveAs.launch("${copyName()}.${format.ext}") }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Als Datei speichern …") }
            if (busy) Text("Exportiere …", style = MaterialTheme.typography.bodySmall)
            HorizontalDivider()
            Text("Download-Knopf oben rechts", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                QuickSave.entries.forEach { q -> FilterChip(selected = quick == q, onClick = { onQuick(q) }, label = { Text(q.label) }) }
            }
            Text("${quick.hint}. Auch durch Gedrückthalten des Knopfs zu ändern.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
