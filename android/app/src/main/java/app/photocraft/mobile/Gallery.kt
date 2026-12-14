package app.photocraft.mobile

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Ein Foto aus der Mediathek. */
private class Photo(val uri: Uri, val bucketId: Long, val bucket: String, val favorite: Boolean)

/** Ordner-Auswahl oben: alle Fotos, Favoriten oder ein Ordner (bucket). */
private data class Album(val key: String, val name: String, val count: Int)

private const val ALL = "all"
private const val FAV = "fav"

private fun loadPhotos(context: Context): List<Photo> {
    val fav = Build.VERSION.SDK_INT >= 30
    val proj = buildList {
        add(MediaStore.Images.Media._ID)
        add(MediaStore.Images.Media.BUCKET_ID)
        add(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
        if (fav) add(MediaStore.MediaColumns.IS_FAVORITE)
    }.toTypedArray()
    val base = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    val out = ArrayList<Photo>()
    context.contentResolver.query(base, proj, null, null, "${MediaStore.Images.Media.DATE_ADDED} DESC")?.use { c ->
        while (c.moveToNext()) {
            out += Photo(
                ContentUris.withAppendedId(base, c.getLong(0)),
                c.getLong(1),
                c.getString(2) ?: "Ohne Ordner",
                fav && c.getInt(3) == 1,
            )
        }
    }
    return out
}

private fun hasMediaAccess(context: Context): Boolean {
    fun ok(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
    return when {
        Build.VERSION.SDK_INT >= 34 -> ok(Manifest.permission.READ_MEDIA_IMAGES) || ok(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT >= 33 -> ok(Manifest.permission.READ_MEDIA_IMAGES)
        else -> ok(Manifest.permission.READ_EXTERNAL_STORAGE)
    }
}

private fun mediaPermissions(): Array<String> = when {
    Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
    Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
    else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
}

/** Vorschaubilder im Speicher (ca. 40 MB). */
private val thumbs = object : LruCache<Uri, Bitmap>(40 * 1024 * 1024) {
    override fun sizeOf(key: Uri, value: Bitmap) = value.byteCount
}

@Composable
private fun Thumb(uri: Uri, onClick: () -> Unit) {
    val context = LocalContext.current
    val bmp by produceState(thumbs.get(uri), uri) {
        if (value == null) value = withContext(Dispatchers.IO) {
            runCatching { context.contentResolver.loadThumbnail(uri, Size(320, 320), null) }.getOrNull()?.also { thumbs.put(uri, it) }
        }
    }
    Box(
        Modifier.aspectRatio(1f).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant).clickable(onClick = onClick),
    ) {
        bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}

/** Startbildschirm: Fotos der Mediathek mit Ordnerwahl, dazu „Datei öffnen“ und Wiederherstellen. */
@Composable
fun GalleryScreen(canRestore: Boolean, onOpen: (Uri) -> Unit, onPickFile: () -> Unit, onRestore: () -> Unit, message: String?) {
    val context = LocalContext.current
    var access by remember { mutableStateOf(hasMediaAccess(context)) }
    var photos by remember { mutableStateOf<List<Photo>?>(null) }
    var album by rememberSaveable { mutableStateOf(ALL) }
    var menu by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { access = hasMediaAccess(context) }
    LaunchedEffect(access) {
        if (access) photos = withContext(Dispatchers.IO) { runCatching { loadPhotos(context) }.getOrDefault(emptyList()) }
    }
    val all = photos.orEmpty()
    val albums = remember(photos) {
        buildList {
            add(Album(ALL, "Alle Fotos", all.size))
            if (Build.VERSION.SDK_INT >= 30) add(Album(FAV, "Favoriten", all.count { it.favorite }))
            all.groupBy { it.bucketId }.map { (id, l) -> Album(id.toString(), l.first().bucket, l.size) }
                .sortedByDescending { it.count }.forEach { add(it) }
        }
    }
    val current = albums.firstOrNull { it.key == album } ?: albums.first()
    val shown = remember(photos, album) {
        when (album) {
            ALL -> all
            FAV -> all.filter { it.favorite }
            else -> all.filter { it.bucketId.toString() == album }
        }
    }
    val grid = rememberLazyGridState()
    LaunchedEffect(album) { grid.scrollToItem(0) }

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "PhotoCraft", Modifier.weight(1f), color = MaterialTheme.colorScheme.primary,
                fontSize = 32.sp, fontWeight = FontWeight.Black, letterSpacing = 0.5.sp,
            )
            if (canRestore) IconButton(onClick = onRestore) { Icon(Icons.Outlined.History, "Letzte Bearbeitung wiederherstellen") }
            IconButton(onClick = onPickFile) { Icon(Icons.Outlined.FolderOpen, "Datei öffnen (auch PSD)") }
        }
        if (message != null) Text(message, Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        if (!access) {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Damit deine Fotos hier erscheinen, braucht die App Zugriff auf Bilder.", textAlign = TextAlign.Center)
                Button(onClick = { ask.launch(mediaPermissions()) }, Modifier.padding(top = 12.dp)) { Text("Zugriff erlauben") }
                TextButton(onClick = onPickFile) { Text("Stattdessen Datei auswählen") }
            }
            return@Column
        }
        Box(Modifier.padding(vertical = 12.dp)) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.primaryContainer)
                    .clickable { menu = true }.padding(horizontal = 20.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(current.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
                Icon(Icons.Rounded.KeyboardArrowDown, "Ordner wählen", tint = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, modifier = Modifier.heightIn(max = 420.dp)) {
                albums.forEach { a ->
                    DropdownMenuItem(
                        text = { Text(a.name, fontWeight = if (a.key == album) FontWeight.Bold else null) },
                        trailingIcon = { Text("${a.count}", color = MaterialTheme.colorScheme.onSurfaceVariant) },
                        onClick = { menu = false; album = a.key },
                    )
                }
            }
        }
        if (photos != null && shown.isEmpty()) {
            Text(
                if (album == FAV) "Keine Favoriten gefunden. Markiere Fotos in der Galerie mit dem Herz." else "Keine Fotos.",
                Modifier.fillMaxWidth().padding(top = 32.dp), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        LazyVerticalGrid(
            GridCells.Fixed(3), state = grid,
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 16.dp),
        ) {
            items(shown, key = { it.uri.toString() }) { p -> Thumb(p.uri) { onOpen(p.uri) } }
        }
    }
}
