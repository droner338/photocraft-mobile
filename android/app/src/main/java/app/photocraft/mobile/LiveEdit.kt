package app.photocraft.mobile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Ein Engine-Befehl für [LiveEdit]; [px] nennt Parameter in Bildpunkten (werden für die Vorschau umgerechnet). */
fun step(id: String, params: JSONObject, vararg px: String): JSONObject =
    JSONObject().put("id", id).put("params", params).put("px", JSONArray(px.toList()))

fun steps(vararg s: JSONObject?): JSONArray = JSONArray().apply { s.forEach { if (it != null) put(it) } }

/**
 * Zeigt Änderungen schon beim Schieben (auf einer verkleinerten Kopie) und übernimmt sie erst mit [commit].
 * Schritte kommen als Funktion und werden erst gebaut, wenn sie dran sind, also immer zum aktuellen Dokument.
 */
class LiveEdit(private val scope: CoroutineScope, private val onState: (DocInfo) -> Unit, private val onError: (Throwable) -> Unit) {
    private val lock = Mutex()
    private var next: (() -> JSONArray)? = null
    private var pumping = false

    /** Gerade wird eine Änderung ins volle Bild übernommen. */
    var busy by mutableStateOf(false)
        private set

    /** Das Bild zeigt gerade eine Vorschau, nicht den Stand des Dokuments. */
    var showing by mutableStateOf(false)
        private set

    /** Vorschau zeigen. Kommen Werte schneller, als gerechnet werden kann, zählt nur der neueste. */
    fun preview(steps: () -> JSONArray) {
        next = steps
        showing = true
        if (pumping) return
        pumping = true
        scope.launch {
            try {
                while (next != null) lock.withLock {
                    val s = next ?: return@withLock
                    next = null
                    val json = s().toString()
                    withContext(Dispatchers.Default) { NativeEngine.preview(json) }
                }
            } catch (t: Throwable) {
                next = null
                showing = false
                onError(t)
            } finally {
                pumping = false
            }
        }
    }

    /** Änderung übernehmen (ein Rückgängig-Schritt). */
    fun commit(steps: () -> JSONArray, then: () -> Unit = {}) {
        next = null
        busy = true
        scope.launch {
            try {
                lock.withLock {
                    val json = steps().toString()
                    onState(DocInfo.parse(withContext(Dispatchers.Default) { NativeEngine.apply(json) }))
                }
                then()
            } catch (t: Throwable) {
                onError(t)
            } finally {
                busy = false
                showing = next != null
            }
        }
    }

    /** Vorschau verwerfen. */
    fun cancel() {
        next = null
        showing = false
        scope.launch { lock.withLock { if (next == null) NativeEngine.clearPreview() } }
    }
}
