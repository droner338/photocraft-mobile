# PhotoCraft Mobile

Werbefreier Bildeditor für Android-Smartphones – ein Port von
[PhotoCraft](https://github.com/storytold/photocraft) (Rust). Keine Werbung, kein Tracking,
keine In-App-Käufe, keine Berechtigungen, keine Internetverbindung.

## Herunterladen und installieren

1. Auf dem Handy die neueste APK unter **[Releases](../../releases/latest)** öffnen und
   `PhotoCraftMobile-…apk` herunterladen.
2. Die Datei antippen. Android fragt einmal, ob der Browser bzw. die Dateien-App Apps
   installieren darf – erlauben, dann „Installieren“.
3. Updates: neue APK genauso installieren, die Bearbeitungen bleiben erhalten.

Voraussetzung: Android 10 oder neuer, 64-Bit-ARM (alle aktuellen Galaxy-Geräte).
Die SHA-256-Prüfsumme jeder APK steht in den Release-Notizen.

## Funktionen

- Helles Design; Start mit eigener Galerie: Ordner und Favoriten wählen, Foto antippen
- Öffnen: JPG, PNG, WebP, PSD (mit Ebenen), auch über „Öffnen mit“/„Teilen an“
- Ebenen: anlegen, löschen, anordnen, Sichtbarkeit, Deckkraft, Füllmethode
- Bild: Freistellen, 90°/180° drehen, gerade richten, spiegeln, verkleinern
- Filter: 14 fertige Looks mit Vorschau am eigenen Foto, Stärke per Lineal, Favoriten
- Effekte: Helligkeit, Kontrast, Farbe, Wärme, Belichtung, Schwarzweiß, 8 Blur-Arten, Glow, Vignette, Körnung – alles nachträglich änderbar
- Vorlagen: eigene Filter, Texte und Logos speichern und mit einem Tipp anwenden; Stärke von Filter-Vorlagen per Lineal
- Einfügen: Bild oder Logo (auch PNG mit Transparenz) als Ebene, mit dem Finger verschieben, drehen, vergrößern
- Pinsel und Radierer mit S-Pen-Druck, Ebenenmasken
- Textebenen mit eigenen Schriften (TTF/OTF laden) (auch als ZIP), Deckkraft, Fett/Kursiv/Unterstrichen/Durchgestrichen; Text mit dem Finger verschieben, drehen, vergrößern und breiter ziehen, mit Einrasten und Hilfslinien
- Auch für sehr große Fotos (bis 150 Megapixel getestet)
- Rückgängig/Wiederholen
- Export als JPG, PNG oder PSD; Teilen, in Galerie speichern (Fotos als JPG, wahlweise kompakt mit bis zu 9 Megapixeln oder in voller Auflösung; Bilder mit durchsichtigen Stellen als PNG)
- Automatische Sicherung, wenn Android die App im Hintergrund beendet

## Aufbau

| Ordner | Inhalt |
| --- | --- |
| `photocraft/` | PhotoCraft als unveränderter Git-Submodul (Engine) |
| `rust/bridge/` | JNI-Brücke: Engine-Thread, Befehle, Vulkan-Canvas (wgpu) |
| `android/` | App in Kotlin/Jetpack Compose |
| `M0-Analyse.md` | Ausgangsanalyse des Ports |

## Selbst bauen

Benötigt: Rust (Version aus `rust/rust-toolchain.toml`) mit Ziel `aarch64-linux-android`,
`cargo-ndk`, Android SDK mit NDK 29, JDK 17.

```sh
git clone --recursive https://github.com/droner338/photocraft-mobile
cd photocraft-mobile/rust
cargo ndk -t arm64-v8a -P 29 -o ../android/app/src/main/jniLibs build --release -p photocraft-android-bridge
cd ../android
./gradlew assembleRelease
```

Ohne `android/keystore.properties` wird die APK mit dem Debug-Schlüssel signiert.

## Lizenz

MIT oder Apache-2.0, nach Wahl – wie PhotoCraft selbst. Siehe `LICENSE-MIT`,
`LICENSE-APACHE` und `NOTICE`.
