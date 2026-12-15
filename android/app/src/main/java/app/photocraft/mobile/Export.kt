package app.photocraft.mobile

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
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

/** Eindeutiger Name für jede gespeicherte Kopie, damit sie nie wie das Original heißt. */
private fun copyName(now: Date = Date()) = "PhotoCraft_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(now)

/**
 * Setzt das Aufnahmedatum der Kopie auf jetzt. Die Engine übernimmt sonst das Datum des Ursprungsbilds,
 * und die Galerie sortiert die Kopie bei den alten Bildern ein.
 */
private fun stampNow(file: File, now: Date = Date()) {
    val date = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.ROOT).format(now)
    val zone = SimpleDateFormat("XXX", Locale.ROOT).format(now).let { if (it == "Z") "+00:00" else it }
    val exif = ExifInterface(file)
    for (tag in listOf(ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED)) exif.setAttribute(tag, date)
    for (tag in listOf(ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_DIGITIZED)) exif.setAttribute(tag, zone)
    for (tag in listOf(ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
        ExifInterface.TAG_GPS_DATESTAMP, ExifInterface.TAG_GPS_TIMESTAMP)) exif.setAttribute(tag, null)
    exif.saveAttributes()
}

/** Schreibt das Dokument über die Engine in den Cache und gibt die Datei zurück. Blockiert. */
private fun exportToCache(context: Context, format: ExportFormat, quality: Int): File {
    val dir = File(context.cacheDir, "export").apply { mkdirs() }
    dir.listFiles()?.forEach { it.delete() } // nur unsere eigenen, alten Exporte
    val file = File(dir, "${copyName()}.${format.ext}")
    val params = JSONObject().put("path", file.absolutePath)
    if (format == ExportFormat.Jpg) params.put("quality", quality)
    NativeEngine.query("file.saveACopy", params.toString())
    check(file.exists() && file.length() > 0) { "Export hat keine Datei geschrieben" }
    if (format != ExportFormat.Psd) stampNow(file)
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

/** Legt das Bild als neue Datei unter „Bilder/PhotoCraft“ ab; vorhandene Bilder bleiben unberührt (ohne Speicherberechtigung, ab Android 10). */
private fun saveToGallery(context: Context, file: File, format: ExportFormat) {
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
        put(MediaStore.Images.Media.MIME_TYPE, format.mime)
        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/PhotoCraft")
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val resolver = context.contentResolver
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("Galerie nicht erreichbar")
    try {
        resolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
    } catch (t: Throwable) {
        resolver.delete(uri, null, null)
        throw t
    }
}

/** Download-Knopf: aktuelles Bild ohne Rückfrage als PNG unter „Bilder/PhotoCraft“ speichern. Blockiert. */
fun quickSavePng(context: Context) {
    saveToGallery(context, exportToCache(context, ExportFormat.Png, 12), ExportFormat.Png)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExportSheet(onDismiss: () -> Unit, onResult: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var format by rememberSaveable { mutableStateOf(ExportFormat.Jpg) }
    var quality by remember { mutableFloatStateOf(12f) }
    var busy by remember { mutableStateOf(false) }

    fun withExport(action: String, block: suspend (File) -> Unit) {
        busy = true
        scope.launch {
            try {
                val file = withContext(Dispatchers.Default) { exportToCache(context, format, quality.roundToInt()) }
                block(file)
                onResult(action)
                onDismiss()
            } catch (t: Throwable) {
                onResult("Fehler beim Export: ${t.message ?: t}")
            }
            busy = false
        }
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
                    ExportFormat.Jpg -> "Kleinste Datei, ohne Transparenz und Ebenen."
                    ExportFormat.Png -> "Verlustfrei, mit Transparenz, ohne Ebenen."
                    ExportFormat.Psd -> "Alle Ebenen, Masken, Texte und Korrekturen bleiben erhalten."
                },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { withExport("Geteilt") { shareFile(context, it, format) } }, enabled = !busy, modifier = Modifier.weight(1f)) { Text("Teilen") }
                if (format != ExportFormat.Psd) {
                    OutlinedButton(onClick = { withExport("In Galerie gespeichert") { f -> withContext(Dispatchers.IO) { saveToGallery(context, f, format) } } }, enabled = !busy, modifier = Modifier.weight(1f)) {
                        Text("In Galerie")
                    }
                }
            }
            OutlinedButton(onClick = { saveAs.launch("${copyName()}.${format.ext}") }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Als Datei speichern …") }
            if (busy) Text("Exportiere …", style = MaterialTheme.typography.bodySmall)
        }
    }
}
