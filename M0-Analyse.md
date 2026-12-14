# M0 – Analyse PhotoCraft für Android

Stand: 13.12.2026 · PhotoCraft `3436fbb949` (v0.24.6) · craft-libs `b0b8826f`

## 1. Werkzeuge auf dem PC

| Werkzeug | Status |
| --- | --- |
| Git | vorhanden |
| JDK 17 (Microsoft) | vorhanden, `JAVA_HOME` gesetzt |
| Visual Studio Build Tools 2026 (MSVC) | vorhanden (braucht Rust unter Windows) |
| Android Studio 2026.2 | installiert, aber nie eingerichtet |
| Android SDK, Platform-Tools (adb), Build-Tools | **fehlt** |
| Android NDK | **fehlt** |
| rustup / cargo | **fehlt** – PhotoCraft verlangt Rust **1.100.0** (`rust-toolchain.toml`) |
| Rust-Targets `aarch64-linux-android`, `x86_64-linux-android` | **fehlt** |
| cargo-ndk | **fehlt** |

Freier Platz auf C: ~297 GB.

## 2. Struktur

Workspace: 24 Crates unter `crates/`, 4 Apps unter `apps/`, plus `xtask`.
Ein großer Teil des Codes liegt **nicht** im Repo, sondern im Schwester-Repo `storytold/craft-libs` (261 Crates, per Git-Rev gepinnt): PSD, Codecs, Farbmanagement, Schriften, Einstellungen, Fenster.

| Crate | Zeilen | Rolle | Für Android |
| --- | ---: | --- | --- |
| geom, color, raster, doc, ops | 2–9 k | Grundtypen, Kacheln, Dokumentmodell, Undo-Ops | übernehmen |
| compose | 38 k | CPU-Compositor (rayon) | übernehmen |
| paint, vector, text | 7–23 k | Pinsel, Vektoren, Text-Layout (parley) | übernehmen; Schriften s. u. |
| algo | 100 k | Filter, Einstellungen | übernehmen |
| raw | 14 k | Kamera-RAW | übernehmen (nicht MVP) |
| format | 12 k | Eigenes Dateiformat, atomisches Speichern | übernehmen, hat schon Android-Zweige |
| io | 78 k | Import/Export aller Formate inkl. PSD | übernehmen |
| gpu | 23 k | wgpu-Compositor, offscreen | übernehmen, Feature `vulkan` |
| engine-core | 256 k | Befehle, Session, Prefs, Speicher | übernehmen; zieht `craft`-UI-Teile mit |
| engine-paint, engine-vector, engine | 14–51 k | Werkzeug-Befehle, Fassade | übernehmen |
| plugins | 2 k | Filter-Plug-ins | mitkompiliert, nicht genutzt |
| automation | 17 k | JSON/MCP-Steuerkanal | **weglassen** (Nicht-Ziel) |
| ipp | <1 k | Drucken (CUPS) | wird auf Android mitgezogen, ungenutzt |
| ui-egui | **479 k** | gesamte Desktop-Oberfläche | **nicht verwenden** (s. Empfehlung) |
| testkit, oil-round-proof | klein | Tests | – |
| apps/photocraft | 16 k | Desktop-Start (eframe, rfd, winit) | **nicht verwenden** |
| apps/photocraft-cli | 5 k | Kommandozeile | Vorlage für die Brücke (`Session::new`) |

## 3. Plattformabhängiger Code

Wichtig vorab: Android ist in Rust `unix`, aber **nicht** `linux`. Viele Stellen haben einen Fallback für „anderes Unix“, dort landet Android.

**Dateizugriff**
- Engine arbeitet durchgehend mit Pfaden (`std::fs`, ~2 500 Stellen). Android liefert aus Galerie/Dateiauswahl aber `content://`-URIs.
- Lösung ohne Engine-Änderung: Kotlin kopiert die Datei in den App-Cache (oder reicht einen Pfad `/proc/self/fd/N` durch); Export umgekehrt.
- `format` (atomisches Speichern) kennt Android schon (`target_os = "android"` in `atomic`, `noreplace`, `store`).
- Einstellungs-/Cache-Ordner kommen aus dem Crate `dirs` (craft-settings). Auf Android leer → Brücke setzt vor dem Start `HOME`/`XDG_*` auf App-Ordner.
- Scratch/Auslagerung (`raster::spill`, `statvfs`) läuft über `rustix`, funktioniert auf Android.

**Fenster**
- Nur in `ui-egui` und `apps/photocraft`: eframe, winit (Fork), rfd, arboard, x11rb, wayland, objc2, winsafe.
- `craft-host` hängt fest an `egui` → egui wird auch in die Engine kompiliert (reiner Rust-Code, kostet nur APK-Größe).
- `engine-core` aktiviert `craft`-Features `imaging → color-ui → window, platform, settings`. `craft-window` hat nur Linux/Mac/Windows-Abhängigkeiten, sollte also kompilieren – **in M1 zu bestätigen**.

**Schriften**
- `craft-font-catalog` erkennt Android ausdrücklich als „keine Schriftordner“ (`Os::None`). Es werden also keine Systemschriften gefunden.
- Lösung: Schriften mitliefern und/oder `/system/fonts` über einen eigenen Ordner-Eintrag anbinden (`CRAFT_FONTS_DIR` wird im text-Crate schon ausgewertet).
- `text/cjk.rs`: Systemsprache nur für macOS/Windows → auf Android `None`, Locale über die Brücke setzen.

**Threads**
- rayon in fast allen Engine-Crates, dazu `std::thread` (~260 Stellen). Beides läuft auf Android.
- Achtung: kein Engine-Aufruf auf dem Android-UI-Thread (ANR nach 5 s) → eigener Worker-Thread in der Brücke.

**Speicher**
- `engine-core/memory.rs` und `raster/memory/system.rs` lesen RAM nur auf Linux/macOS/Windows/FreeBSD → auf Android „unbekannt“.
- Spec sieht ohnehin ein gerätegerechtes Limit vor: Kotlin liest `ActivityManager.MemoryInfo`, Brücke setzt das Limit.
- `malloc_tuning` nur für glibc → auf Android leer, ok.

**GPU**
- `crates/gpu` nutzt wgpu 30 offscreen, erzeugt keine Surface selbst. Feature `vulkan` existiert.
- Für die Anzeige braucht die Brücke eine wgpu-Surface aus `ANativeWindow` (SurfaceView). `raw-window-handle`, `ndk`, `android-activity` sind bereits im Cargo.lock.
- Vulkan ab Android 10 (API 29) zuverlässig; GLES-Fallback ggf. später.

**Sonstiges**
- Workspace verbietet `unsafe` (`unsafe_code = "forbid"`). JNI braucht `unsafe` → Brücke als eigene Crate **außerhalb** des PhotoCraft-Workspace.
- Drucken (`craft-print`, `photocraft-ipp`) wird über engine-core mitgezogen; nicht nutzbar, stört nur die Größe.

## 4. Empfehlung: egui oder Jetpack Compose

**Jetpack Compose für die Oberfläche, Canvas in Rust/wgpu auf einer SurfaceView.**

Gründe gegen egui auf Android:
- `ui-egui` ist 479 000 Zeilen Desktop-Oberfläche: 587 Stellen Fenster/Viewport-Logik, 55 Menüleisten, Hover-Tooltips, Rechtsklick-Menüs, aber nur 6 Stellen mit Touch. Ein Umbau auf Telefon-Layout wäre fast ein Neubau – in Code, den wir laut Grundsatz nicht ändern wollen.
- Dateiauswahl, Galerie, Teilen, Tastatur (IME) und Stift-Druck müssen auf Android sowieso über Kotlin/JNI laufen; egui hat dafür nichts (rfd/arboard gibt es dort nicht).
- egui auf Android (winit + android-activity) ist experimentell: Text-Eingabe, Rückgeste, Lebenszyklus (App im Hintergrund → Surface weg) sind lückenhaft.

Gründe für Compose:
- Native Touch-Bedienung, Material-Bausteine (Ebenenliste, Schieberegler, Bottom-Sheets) für wenig Code.
- Saubere Trennung wie im Spec: Kotlin-UI → Brücke → unveränderte Engine.
- Das Canvas bleibt Rust: Engine rendert per wgpu/Vulkan direkt in die SurfaceView, Pinch/Pan kommen aus Kotlin als Kamera-Parameter.

Kosten: Die MVP-Bedienelemente (ca. 10 Panels) werden in Kotlin neu gebaut. Das ist ohnehin nötig, weil die Desktop-Panels für 6-Zoll-Touch nicht taugen.

## 5. Vorschlag für M1 (Machbarkeit)

1. Werkzeuge installieren (Abschnitt 1).
2. Neben `photocraft/` eine eigene Crate `photocraft-android-bridge` (cdylib, JNI) anlegen, die nur `photocraft-engine` + `photocraft-io` nutzt.
3. `cargo ndk -t arm64-v8a build` – hier zeigt sich, ob engine-core samt craft-Features für Android kompiliert. Erwartete Baustellen: Build-Skripte (i18n, Fonts), C-Abhängigkeiten.
4. Leere Compose-App: Datei wählen → in Cache kopieren → PSD laden → zusammengesetztes Bild als Bitmap anzeigen.
