package app.photocraft.mobile

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Eine Schriftfamilie für die Auswahl; [typeface] nur bei eigenen Schriften (für die Vorschau). */
data class FontChoice(val name: String, val custom: Boolean, val typeface: Typeface? = null)

/**
 * Eigene Schriften: liegen als Kopie in `files/fonts/` und werden bei jedem Start in der Engine registriert.
 */
object FontStore {
    private val custom = linkedMapOf<String, Typeface?>()

    @Volatile
    private var loaded = false

    private fun dir(context: Context) = File(context.filesDir, "fonts").apply { mkdirs() }

    private fun register(file: File): List<String> {
        val arr = JSONArray(NativeEngine.registerFont(file.readBytes()))
        val names = (0 until arr.length()).map { arr.getString(it) }
        val tf = runCatching { Typeface.createFromFile(file) }.getOrNull()
        synchronized(custom) { names.forEach { custom[it] = tf } }
        return names
    }

    /** Alle gespeicherten Schriften registrieren (einmal pro Prozess, im Hintergrund). */
    fun loadAll(context: Context) {
        if (loaded) return
        loaded = true
        dir(context).listFiles()?.sortedBy { it.name }?.forEach { f -> runCatching { register(f) } }
    }

    /** Schriftdatei übernehmen. Gibt die Familiennamen zurück; wirft bei ungültiger Datei. Blockiert. */
    fun import(context: Context, uri: Uri, displayName: String): List<String> {
        loadAll(context)
        val safe = displayName.replace(Regex("[^A-Za-z0-9._ -]"), "_").ifBlank { "schrift.ttf" }
        val target = File(dir(context), safe).let { if (it.exists()) File(dir(context), "${System.currentTimeMillis()}-$safe") else it }
        context.contentResolver.openInputStream(uri)!!.use { input -> target.outputStream().use { input.copyTo(it) } }
        val names = runCatching { register(target) }.getOrDefault(emptyList())
        if (names.isEmpty()) {
            target.delete() // unsere eigene, gerade angelegte Kopie
            error("Keine gültige Schriftdatei (TTF, OTF oder TTC)")
        }
        return names
    }

    /** Eigene Schriften zuerst, dann alle anderen, die die Engine kennt. Blockiert. */
    fun families(context: Context): List<FontChoice> {
        loadAll(context)
        val own = synchronized(custom) { custom.map { (n, tf) -> FontChoice(n, true, tf) } }
        val others = runCatching {
            val arr = JSONObject(NativeEngine.query("type.fonts", "{}")).optJSONArray("families") ?: JSONArray()
            (0 until arr.length()).map { arr.getString(it) }
        }.getOrDefault(emptyList())
        val ownNames = own.map { it.name }.toSet()
        return own + others.filter { it !in ownNames }.map { FontChoice(it, false) }
    }
}
