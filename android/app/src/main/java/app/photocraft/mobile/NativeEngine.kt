package app.photocraft.mobile

import android.view.Surface

/** Aufrufe in die Rust-Brücke (rust/bridge). `open` blockiert: nie auf dem UI-Thread aufrufen. */
object NativeEngine {
    init {
        System.loadLibrary("photocraft_android")
    }

    /** Startet die Engine. Einmal beim Start. [memoryLimitMb] = Obergrenze für Bilddaten und Verlauf. */
    external fun init(filesDir: String, cacheDir: String, memoryLimitMb: Int)

    /** Öffnet eine Datei und zeigt sie im Canvas. Ergebnis: [breite, höhe, millisekunden]. Wirft bei Fehlern. */
    external fun open(name: String, data: ByteArray): IntArray

    external fun surfaceCreated(surface: Surface, width: Int, height: Int)
    external fun surfaceChanged(width: Int, height: Int)

    /** Kehrt erst zurück, wenn der Renderer die Fläche nicht mehr benutzt. */
    external fun surfaceDestroyed()

    /** Bildpunkt (x, y) erscheint auf dem Schirm bei (x·scale + ox, y·scale + oy). */
    external fun setView(scale: Float, ox: Float, oy: Float)

    /** Letzte Meldung des Renderers, z. B. der GPU-Name. */
    external fun status(): String

    /** Ebenen (oben zuerst) und Verlaufszustand als JSON. Blockiert kurz. */
    external fun state(): String

    /** Führt einen Engine-Befehl aus, zeichnet neu, gibt den neuen Zustand als JSON zurück. Blockiert. */
    external fun command(id: String, paramsJson: String): String

    /** Abfrage ohne Neuzeichnen (z. B. `type.info`), Ergebnis als JSON. Blockiert. */
    external fun query(id: String, paramsJson: String): String

    /** Schriftdatei registrieren; JSON-Liste der Familiennamen (leer = ungültig). */
    external fun registerFont(bytes: ByteArray): String

    /** Füllmethoden als JSON: [[key, englischer Name], …]. */
    external fun blendModes(): String
}
