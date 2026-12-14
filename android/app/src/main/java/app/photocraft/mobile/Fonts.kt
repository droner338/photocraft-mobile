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

    private val FONT_EXT = Regex(".*\\.(ttf|otf|ttc)$", RegexOption.IGNORE_CASE)

    private fun safeName(name: String) = name.replace(Regex("[^A-Za-z0-9._ -]"), "_").ifBlank { "schrift.ttf" }

    /** Neue Datei in `files/fonts`, ohne eine bestehende zu überschreiben. */
    private fun newTarget(context: Context, name: String): File {
        val safe = safeName(name)
        return File(dir(context), safe).let { if (it.exists()) File(dir(context), "${System.nanoTime()}-$safe") else it }
    }

    /** Kopie registrieren; bei ungültiger Schrift die eigene Kopie wieder entfernen. */
    private fun keep(target: File): List<String> {
        val names = runCatching { register(target) }.getOrDefault(emptyList())
        if (names.isEmpty()) target.delete() // unsere eigene, gerade angelegte Kopie
        return names
    }

    /**
     * Schriftdatei übernehmen: TTF/OTF/TTC oder ein ZIP (z. B. von Google Fonts), aus dem alle Schriften
     * übernommen werden. Gibt die Familiennamen zurück; wirft, wenn keine gültige Schrift dabei ist. Blockiert.
     */
    fun import(context: Context, uri: Uri, displayName: String): List<String> {
        loadAll(context)
        val bytes = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        val isZip = bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
        val names = if (isZip) {
            val found = mutableListOf<String>()
            java.util.zip.ZipInputStream(bytes.inputStream()).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    val base = e.name.substringAfterLast('/')
                    if (e.isDirectory || !FONT_EXT.matches(base) || base.startsWith("._")) continue
                    val target = newTarget(context, base)
                    target.outputStream().use { zip.copyTo(it) }
                    found += keep(target)
                }
            }
            if (found.isEmpty()) error("Im ZIP ist keine Schrift (TTF, OTF oder TTC)")
            found.distinct()
        } else {
            val target = newTarget(context, displayName)
            target.writeBytes(bytes)
            keep(target).ifEmpty { error("Keine gültige Schriftdatei (TTF, OTF, TTC oder ZIP)") }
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
