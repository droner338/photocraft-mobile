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

    /** Zeigt das Ergebnis der Schritte (JSON-Liste, siehe LiveEdit) als Vorschau, ohne das Dokument zu ändern. Blockiert. */
    external fun preview(stepsJson: String)

    /** Kleines Bild (längste Seite [side]) vom Ergebnis der Schritte: `[breite, höhe, argb…]`. Blockiert. */
    external fun thumb(stepsJson: String, side: Int): IntArray

    /**
     * Große Bilder zeigt der Canvas verkleinert: den sichtbaren Ausschnitt in voller Schärfe darüberlegen.
     * 0 = nicht nötig, 1 = Effekte werden noch gerechnet (gleich noch einmal fragen), 2 = zu sehen. Blockiert.
     */
    external fun detail(x0: Int, y0: Int, x1: Int, y1: Int, zoom: Float): Int

    /**
     * Hebt eine Ebene an, damit [moveLift] sie ohne Neurechnen bewegen kann. [zoom] = Bildschirmpunkte je Bildpunkt.
     * false: geht bei dieser Ebene nicht. Blockiert.
     */
    external fun lift(layer: Long, zoom: Float): Boolean

    /** Zeigt die angehobene Ebene in neuer Lage (Abbildung wie `matrix` bei `edit.transform`); gilt bis zum nächsten Bild. */
    external fun moveLift(a: Float, b: Float, c: Float, d: Float, e: Float, f: Float)

    /** Legt die angehobene Ebene wieder ab. */
    external fun dropLift()

    /** Rechnet noch offene Effekte im Hintergrund fertig, damit das Speichern nicht darauf warten muss. */
    external fun warm()

    /** Schreibt das fertige Bild ([ext] png oder jpg) mit neuem Aufnahmedatum in die offene Datei [fd]. Blockiert. */
    external fun export(fd: Int, ext: String, quality: Int, date: String, zone: String): Boolean

    external fun clearPreview()

    /** Führt die Schritte als einen Rückgängig-Schritt aus; Ergebnis wie [command]. Blockiert. */
    external fun apply(stepsJson: String): String

    /** Vorher/Nachher: bei true das Bild wie beim Öffnen zeigen. */
    external fun compare(on: Boolean)

    /** Abfrage ohne Neuzeichnen (z. B. `type.info`), Ergebnis als JSON. Blockiert. */
    external fun query(id: String, paramsJson: String): String

    /** Schriftdatei registrieren; JSON-Liste der Familiennamen (leer = ungültig). */
    external fun registerFont(bytes: ByteArray): String

    /** Füllmethoden als JSON: [[key, englischer Name], …]. */
    external fun blendModes(): String
}
