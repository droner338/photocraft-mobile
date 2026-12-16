//! Ein langlebiger Engine-Thread mit großem Stack, der die PhotoCraft-`Session` besitzt.
//! Aufrufe aus Kotlin schicken Aufträge hierher und warten auf das Ergebnis.

use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::PathBuf;
use std::sync::mpsc::{Sender, channel, sync_channel};
use std::sync::{Mutex, OnceLock};

use photocraft_engine::Session;

/// Android-Threads haben nur ~1 MB Stack, die Engine rekursiert tief.
const ENGINE_STACK: usize = 64 << 20;

type Job = Box<dyn FnOnce(&mut Session) + Send>;

static ENGINE: OnceLock<Mutex<Sender<Job>>> = OnceLock::new();

/// Arbeitsordner und Speichergrenze für die Engine.
#[derive(Clone, Debug)]
pub struct Config {
    pub files_dir: PathBuf,
    pub cache_dir: PathBuf,
    /// Obergrenze für Bilddaten und Verlauf, in MB. 0 = Engine-Standard.
    pub memory_limit_mb: u32,
}

/// Setzt die Ordner, die die Engine über `dirs` sucht. Android kennt `HOME`/`XDG_*` nicht.
fn init_dirs(cfg: &Config) {
    let pairs = [
        ("HOME", cfg.files_dir.clone()),
        ("XDG_CONFIG_HOME", cfg.files_dir.join("config")),
        ("XDG_DATA_HOME", cfg.files_dir.join("data")),
        ("XDG_CACHE_HOME", cfg.cache_dir.clone()),
        ("TMPDIR", cfg.cache_dir.join("tmp")),
    ];
    for (key, dir) in pairs {
        let _ = std::fs::create_dir_all(&dir);
        // SAFETY: läuft einmal, bevor der Engine-Thread startet.
        unsafe { std::env::set_var(key, &dir) };
    }
}

/// Engine-Einstellungen fürs Handy: Speichergrenze, Auslagerungsordner im App-Cache.
fn apply_config(session: &mut Session, cfg: &Config) {
    let scratch = cfg.cache_dir.join("scratch");
    let _ = std::fs::create_dir_all(&scratch);
    let limit = cfg.memory_limit_mb;
    session.edit_prefs(|p| {
        if limit > 0 {
            p.performance.memory_usage_mb = limit;
            p.performance.memory_usage_percent = None;
        }
        if let Some(disk) = p.scratch_disks.disks.first_mut() {
            disk.path = scratch.to_string_lossy().into_owned();
            disk.enabled = true;
        }
        // Auslagerung auf den Telefonspeicher begrenzen.
        p.scratch_disks.size_limit_mb = 4096;
    });
}

/// Startet den Engine-Thread einmal. Spätere Aufrufe ändern nichts.
pub fn start(cfg: Config) {
    ENGINE.get_or_init(|| {
        init_dirs(&cfg);
        let (tx, rx) = channel::<Job>();
        std::thread::Builder::new()
            .name("pc-engine".into())
            .stack_size(ENGINE_STACK)
            .spawn(move || {
                let mut session = Session::new();
                apply_config(&mut session, &cfg);
                while let Ok(job) = rx.recv() {
                    // Eine Panik in einem Auftrag darf den Thread nicht beenden.
                    let _ = catch_unwind(AssertUnwindSafe(|| job(&mut session)));
                }
            })
            .expect("Engine-Thread starten");
        Mutex::new(tx)
    });
}

/// Führt `f` auf dem Engine-Thread aus und wartet auf das Ergebnis.
pub fn run<R: Send + 'static>(f: impl FnOnce(&mut Session) -> R + Send + 'static) -> Result<R, String> {
    let sender = ENGINE.get().ok_or("Engine nicht gestartet")?.lock().map_err(|e| e.to_string())?.clone();
    let (tx, rx) = sync_channel(1);
    sender
        .send(Box::new(move |s: &mut Session| {
            let _ = tx.send(f(s));
        }))
        .map_err(|_| "Engine-Thread beendet".to_string())?;
    rx.recv().map_err(|_| "Engine-Auftrag abgebrochen (Panik in der Engine)".to_string())
}

/// Zusammengesetztes Bild, vormultipliziertes RGBA8.
pub struct Image {
    pub width: u32,
    pub height: u32,
    pub rgba: Vec<u8>,
}

impl Image {
    /// Verkleinerte Kopie (wiederholt halbiert), längste Seite höchstens `max_side`.
    pub fn reduced(&self, max_side: u32) -> Image {
        let mut n = 1;
        while self.width.max(self.height) / n > max_side {
            n *= 2;
        }
        self.shrink(n)
    }

    /// Fasst je `n`×`n` Bildpunkte zu einem zusammen.
    pub fn shrink(&self, n: u32) -> Image {
        let (w, h) = ((self.width / n).max(1), (self.height / n).max(1));
        let mut rgba = Vec::with_capacity(w as usize * h as usize * 4);
        let stride = self.width as usize * 4;
        for y in 0..h {
            for x in 0..w {
                let (x0, x1) = (x * n, ((x + 1) * n).min(self.width));
                let (y0, y1) = (y * n, ((y + 1) * n).min(self.height));
                let mut sum = [0u32; 4];
                for sy in y0..y1 {
                    let row = sy as usize * stride;
                    for p in self.rgba[row + x0 as usize * 4..row + x1 as usize * 4].chunks_exact(4) {
                        for c in 0..4 {
                            sum[c] += u32::from(p[c]);
                        }
                    }
                }
                let count = ((x1 - x0) * (y1 - y0)).max(1);
                rgba.extend(sum.map(|v| ((v + count / 2) / count) as u8));
            }
        }
        Image { width: w, height: h, rgba }
    }
}

/// Öffnet eine Datei aus Bytes als einziges Dokument und rendert sie bandweise nach RGBA8.
/// Bandweise heißt: nie eine volle Float-Kopie (bei 12 MP wären das ~190 MB).
pub fn open_and_render(session: &mut Session, name: &str, bytes: &[u8]) -> Result<Image, String> {
    open(session, name, bytes)?;
    render_rgba(&session.active().ok_or("Kein Dokument geöffnet")?.doc)
}

/// Öffnet eine Datei aus Bytes als einziges Dokument.
pub fn open(session: &mut Session, name: &str, bytes: &[u8]) -> Result<(), String> {
    // Vorheriges Dokument verwerfen: M2 zeigt genau eins.
    let prefs = session.prefs().clone();
    *session = Session::new();
    session.edit_prefs(|p| *p = prefs);

    photocraft_engine::file_cmds::open_bytes_as(session, name, bytes, None, None).map_err(|e| e.to_string())?;
    // Schrift darf höchstens 1296 pt groß sein. Bei den üblichen 72 dpi wäre das in sehr großen Fotos zu klein, dort
    // gilt deshalb eine feinere Auflösung. Dokumente mit Ebenen bleiben, wie sie sind: Ihre Texte würden sich ändern.
    if let Some(st) = session.active_mut() {
        let dpi = st.doc.size.width.max(st.doc.size.height) as f32 / 18.0;
        if st.doc.layers.len() == 1 && matches!(st.doc.layers[0].content, photocraft_doc::LayerContent::Raster(_)) && st.doc.resolution_dpi < dpi {
            std::sync::Arc::make_mut(st.doc_mut()).resolution_dpi = dpi.ceil();
        }
    }
    Ok(())
}

/// Rendert das ganze Dokument bandweise in vormultipliziertes RGBA8.
pub fn render_rgba(doc: &photocraft_doc::Document) -> Result<Image, String> {
    render_rect(doc, doc.bounds())
}

// ---------------------------------------------------------------------------------------------
// M3: Ebenen, Befehle, Teil-Neuzeichnen

/// Ein neu gerenderter Bereich des Bildes (vormultipliziertes RGBA8).
pub struct Patch {
    pub x: u32,
    pub y: u32,
    pub image: Image,
}

/// Was nach einem Befehl neu gezeichnet werden muss.
pub enum Redraw {
    Nothing,
    Region(Patch),
    Full(Image),
}

/// Ebenen und Verlaufszustand für die App, als JSON. Ebenen von oben nach unten.
pub fn state_json(session: &Session, last_render_ms: u128) -> String {
    let Some(st) = session.active() else { return "{\"layers\":[]}".into() };
    let doc = &st.doc;
    let active = st.active_layer();
    let selected = st.selected_layers();
    let mut layers: Vec<serde_json::Value> = doc
        .walk()
        .into_iter()
        .map(|(_, depth, l)| {
            serde_json::json!({
                "id": l.id.0,
                "name": l.name,
                "kind": l.content.kind_name(),
                "depth": depth,
                "visible": l.visible,
                "opacity": (l.opacity * 100.0).round() as i32,
                "blend": l.blend.key(),
                "active": Some(l.id) == active,
                "selected": selected.contains(&l.id),
                "hasMask": l.mask.is_some(),
                "adjust": adjust_json(&l.content),
                "text": text_json(&l.content, doc.resolution_dpi),
                "fx": fx_json(l),
                "bounds": bounds_json(l),
                "box": box_json(l),
                "angle": angle(&l.content),
            })
        })
        .collect();
    layers.reverse();
    serde_json::json!({
        "width": doc.size.width,
        "height": doc.size.height,
        "resolution": doc.resolution_dpi,
        "layers": layers,
        "canUndo": session.is_enabled("edit.undo"),
        "canRedo": session.is_enabled("edit.redo"),
        "renderMs": last_render_ms,
        "past": st.history.past_len(),
    })
    .to_string()
}

/// Werte der Korrekturen, die die App bearbeiten kann (gleiche Einheiten wie die Befehlsparameter).
fn adjust_json(content: &photocraft_doc::LayerContent) -> serde_json::Value {
    use photocraft_doc::{Adjustment as A, LayerContent};
    let LayerContent::Adjustment(a) = content else { return serde_json::Value::Null };
    match a {
        A::BrightnessContrast { brightness, contrast, .. } => serde_json::json!({"kind":"brightnessContrast","brightness":brightness,"contrast":contrast}),
        A::HueSaturation { hue, saturation, lightness, .. } => serde_json::json!({"kind":"hueSaturation","hue":hue,"saturation":saturation,"lightness":lightness}),
        A::Exposure { exposure, offset, gamma } => serde_json::json!({"kind":"exposure","exposure":exposure,"offset":offset,"gamma":gamma}),
        A::Vibrance { vibrance, saturation, temperature, tint, .. } => serde_json::json!({"kind":"vibrance","vibrance":vibrance,"saturation":saturation,"temperature":temperature,"tint":tint}),
        A::BlackWhite { .. } => serde_json::json!({"kind":"blackWhite"}),
        _ => serde_json::json!({"kind":"other"}),
    }
}

fn hex(c: &photocraft_color::Color) -> String {
    let [r, g, b] = c.to_rgb().map(|v| (v.clamp(0.0, 1.0) * 255.0).round() as u8);
    format!("#{r:02x}{g:02x}{b:02x}")
}

/// Text und Zeichenstil (erster Abschnitt) einer Textebene. `size` = Schriftgröße in Bildpunkten ohne, `scale` = Vergrößerung der Ebene.
fn text_json(content: &photocraft_doc::LayerContent, dpi: f32) -> serde_json::Value {
    let photocraft_doc::LayerContent::Text(t) = content else { return serde_json::Value::Null };
    let run = t.runs.first().map(|r| &r.style);
    let m = t.transform.m;
    serde_json::json!({
        "text": t.text,
        "size": run.map_or(t.size_pt, |r| r.size_pt) * dpi / 72.0,
        "scale": (m[0] * m[3] - m[1] * m[2]).abs().sqrt(),
        "font": run.map_or(&t.font_family, |r| &r.font_family),
        "color": hex(run.map_or(&t.color, |r| &r.color)),
        "bold": run.is_some_and(|r| r.faux_bold),
        "italic": run.is_some_and(|r| r.faux_italic),
        "underline": run.is_some_and(|r| r.underline),
        "strike": run.is_some_and(|r| r.strikethrough),
    })
}

/// Eingeschaltete Effekte, die die App bearbeiten kann (gleiche Einheiten wie die Befehlsparameter).
fn fx_json(l: &photocraft_doc::Layer) -> serde_json::Value {
    use photocraft_doc::{Effect, FxPaint};
    let mut out = serde_json::Map::new();
    let paint = |p: &FxPaint| match p {
        FxPaint::Color(c) => hex(c),
        _ => "#ffffff".into(),
    };
    for e in l.effects.items.iter().filter(|_| l.effects.enabled) {
        let (kind, v) = match e {
            Effect::Stroke(s) if s.common.enabled => ("stroke", serde_json::json!({"color": paint(&s.paint), "size": s.size, "opacity": s.common.opacity * 100.0})),
            Effect::DropShadow(s) if s.common.enabled => (
                "dropShadow",
                serde_json::json!({"color": hex(&s.color), "size": s.size, "spread": s.spread * 100.0, "distance": s.distance, "angle": s.angle, "opacity": s.common.opacity * 100.0}),
            ),
            Effect::OuterGlow(g) if g.common.enabled => (
                "outerGlow",
                serde_json::json!({"color": paint(&g.paint), "size": g.size, "spread": g.spread * 100.0, "opacity": g.common.opacity * 100.0}),
            ),
            _ => continue,
        };
        out.entry(kind).or_insert(v);
    }
    serde_json::Value::Object(out)
}

/// Drehung einer Text- oder eingefügten Ebene in Grad.
fn angle(content: &photocraft_doc::LayerContent) -> f64 {
    use photocraft_doc::LayerContent as C;
    let m = match content {
        C::Text(t) => t.transform.m,
        C::Smart(o) => o.transform.m,
        _ => return 0.0,
    };
    f64::from(m[1]).atan2(f64::from(m[0])).to_degrees()
}

/// Schreibt die Originaldatei einer eingefügten Ebene nach `path` und gibt ihren Dateinamen zurück.
fn export_embedded(session: &Session, p: &serde_json::Value) -> Result<String, String> {
    use photocraft_doc::{LayerContent, LayerId, SmartSource};
    let id = p["layer"].as_u64().ok_or("layer fehlt")?;
    let path = p["path"].as_str().ok_or("path fehlt")?;
    let doc = &session.active().ok_or("Kein Dokument geöffnet")?.doc;
    let layer = doc.layer(LayerId(id)).ok_or("Ebene fehlt")?;
    let LayerContent::Smart(o) = &layer.content else { return Err("Das ist kein eingefügtes Bild".into()) };
    let (file_name, bytes) = match &o.source {
        SmartSource::Embedded { file_name, bytes } => (file_name.clone(), bytes.as_slice()),
        // Aus einer PSD (auch nach dem Wiederherstellen): die Datei steckt in deren eigenen Datenblöcken.
        SmartSource::Linked { path } => photocraft_io::linked::embedded_payload(&doc.metadata, path).ok_or("Die Datei dieses Bildes steckt nicht im Dokument")?,
    };
    std::fs::write(path, bytes).map_err(|e| e.to_string())?;
    Ok(serde_json::json!({"name": file_name}).to_string())
}

/// Wie [`bounds_json`], aber mit der Ebene gedreht: `[Mitte x, Mitte y, Breite, Höhe]`, Drehung wie [`angle`].
fn box_json(l: &photocraft_doc::Layer) -> serde_json::Value {
    let Ok([x0, y0, x1, y1]) = serde_json::from_value::<[i32; 4]>(bounds_json(l)) else { return serde_json::Value::Null };
    let turn = angle(&l.content);
    let (sin, cos) = turn.to_radians().sin_cos();
    let (mut lo, mut hi) = ([f64::MAX; 2], [f64::MIN; 2]);
    match l.surface().filter(|_| turn.abs() > 0.05) {
        // Äußerste Bildpunkte einzelner Zeilen, entlang der gedrehten Achsen gemessen.
        Some(s) => {
            let (fmt, step) = (s.format(), ((y1 - y0) / 300).max(1) as usize);
            let (bytes, size) = (fmt.sample.bytes(), fmt.channels() * fmt.sample.bytes());
            for y in (y0..y1).step_by(step).chain([y1 - 1]) {
                let row = s.to_interleaved(photocraft_doc::Rect::new(x0, y, x1, y + 1));
                let solid = |p: &[u8]| !fmt.alpha || p[size - bytes..].iter().any(|b| *b != 0);
                let (first, last) = (row.chunks_exact(size).position(solid), row.chunks_exact(size).rposition(solid));
                for x in [first.map(|x| x as f64), last.map(|x| x as f64 + 1.0)].into_iter().flatten() {
                    let (x, y) = (f64::from(x0) + x, f64::from(y) + 0.5);
                    for (i, v) in [x * cos + y * sin, y * cos - x * sin].into_iter().enumerate() {
                        (lo[i], hi[i]) = (lo[i].min(v), hi[i].max(v));
                    }
                }
            }
        }
        None => return serde_json::json!([f64::from(x0 + x1) / 2.0, f64::from(y0 + y1) / 2.0, x1 - x0, y1 - y0]),
    }
    if lo[0] > hi[0] {
        return serde_json::Value::Null;
    }
    let (u, v) = ((lo[0] + hi[0]) / 2.0, (lo[1] + hi[1]) / 2.0);
    serde_json::json!([u * cos - v * sin, u * sin + v * cos, hi[0] - lo[0], hi[1] - lo[1]])
}

/// Lage einer Text- oder eingefügten Ebene im Bild: `[x0, y0, x1, y1]`.
pub(crate) fn bounds_json(l: &photocraft_doc::Layer) -> serde_json::Value {
    use photocraft_doc::LayerContent as C;
    if !matches!(l.content, C::Text(_) | C::Smart(_)) {
        return serde_json::Value::Null;
    }
    match l.surface().map(photocraft_compose::bounds::content_bounds) {
        Some(b) if !b.is_empty() => serde_json::json!([b.x0, b.y0, b.x1, b.y1]),
        _ => serde_json::Value::Null,
    }
}

/// Führt einen Abfragebefehl aus (z. B. `type.info`) und gibt dessen Ergebnis als JSON zurück, ohne neu zu zeichnen.
pub fn query(session: &mut Session, id: &str, params: &str) -> Result<String, String> {
    let params: serde_json::Value = if params.trim().is_empty() { serde_json::json!({}) } else { serde_json::from_str(params).map_err(|e| e.to_string())? };
    if id == "app.exportEmbedded" {
        return export_embedded(session, &params);
    }
    session.execute(id, params).map(|v| v.to_string()).map_err(|e| e.to_string())
}

/// Füllmethoden, die auch in PSD gespeichert werden können: `[[key, englischer Name], …]`.
pub fn blend_modes_json() -> String {
    let modes: Vec<[&str; 2]> = photocraft_color::BlendMode::layer_modes().filter(|m| m.has_psd_equivalent()).map(|m| [m.key(), m.label()]).collect();
    serde_json::to_string(&modes).unwrap_or_else(|_| "[]".into())
}

/// Führt einen Engine-Befehl aus und bestimmt, was neu gezeichnet werden muss.
/// Nur Pixeländerungen mit gemeldetem Schadensbereich werden teilweise neu gerendert;
/// Rückgängig/Wiederholen rendern sicherheitshalber ganz.
pub fn command(session: &mut Session, id: &str, params: &str) -> Result<Redraw, String> {
    let params: serde_json::Value = if params.trim().is_empty() { serde_json::json!({}) } else { serde_json::from_str(params).map_err(|e| e.to_string())? };
    let before = session.active().map(|st| st.doc.clone());
    session.execute(id, params).map_err(|e| e.to_string())?;
    let Some(st) = session.active() else { return Ok(Redraw::Nothing) };
    let changed = before.as_ref().is_none_or(|b| !std::sync::Arc::ptr_eq(b, &st.doc));
    if !changed {
        return Ok(Redraw::Nothing);
    }
    let bounds = st.doc.bounds();
    let full = matches!(id, "edit.undo" | "edit.redo") || st.doc.size != before.as_ref().map_or(st.doc.size, |b| b.size);
    match st.last_damage.map(|d| d.intersect(&bounds)) {
        Some(d) if !full && (d.width() == 0 || d.height() == 0) => Ok(Redraw::Nothing),
        Some(d) if !full && d != bounds => Ok(Redraw::Region(Patch { x: (d.x0 - bounds.x0) as u32, y: (d.y0 - bounds.y0) as u32, image: render_rect(&st.doc, d)? })),
        _ => Ok(Redraw::Full(render_rgba(&st.doc)?)),
    }
}

/// Rendert einen Ausschnitt bandweise in vormultipliziertes RGBA8.
pub fn render_rect(doc: &photocraft_doc::Document, rect: photocraft_doc::Rect) -> Result<Image, String> {
    let (w, h) = (rect.width(), rect.height());
    let mut rgba = Vec::new();
    rgba.try_reserve_exact(w as usize * h as usize * 4).map_err(|_| format!("Zu wenig Speicher für {w}×{h} px"))?;
    let to8 = |v: f32| (v.clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
    photocraft_compose::try_render_bands(doc, rect, 0, |band: photocraft_compose::Buffer| {
        for p in &band.px {
            let a = p[3].clamp(0.0, 1.0);
            rgba.extend_from_slice(&[to8(p[0] * a), to8(p[1] * a), to8(p[2] * a), to8(a)]);
        }
        Ok::<(), String>(())
    })
    .map_err(|e| match e {
        photocraft_compose::RenderBandsError::Allocation(e) => format!("Zu wenig Speicher beim Rendern: {e:?}"),
        photocraft_compose::RenderBandsError::Sink(e) => e,
    })?;
    Ok(Image { width: w, height: h, rgba })
}

/// Wie [`render_rect`], aber auf 1/`n` verkleinert und streifenweise, damit nie der ganze Ausschnitt im Speicher liegt.
/// Gibt auch den (auf Vielfache von `n` gekürzten) Ausschnitt zurück.
pub fn render_small(doc: &photocraft_doc::Document, rect: photocraft_doc::Rect, n: u32) -> Result<(photocraft_doc::Rect, Image), String> {
    let n = n.min(rect.width()).min(rect.height()).max(1);
    let (w, h) = (rect.width() / n, rect.height() / n);
    let rect = photocraft_doc::Rect::new(rect.x0, rect.y0, rect.x0 + (w * n) as i32, rect.y0 + (h * n) as i32);
    if n == 1 {
        return Ok((rect, render_rect(doc, rect)?));
    }
    let mut rgba = Vec::with_capacity(w as usize * h as usize * 4);
    let mut y = rect.y0;
    while y < rect.y1 {
        let to = (y + (1024 / n * n).max(n) as i32).min(rect.y1);
        rgba.extend(render_rect(doc, photocraft_doc::Rect::new(rect.x0, y, rect.x1, to))?.shrink(n).rgba);
        y = to;
    }
    Ok((rect, Image { width: w, height: h, rgba }))
}

/// Registriert eine Schriftdatei (TTF/OTF/TTC) für Textebenen und gibt ihre Familiennamen zurück.
/// Leere Liste: keine gültige Schrift.
pub fn register_font(bytes: Vec<u8>) -> Vec<String> {
    let mut eng = photocraft_text::shared().lock().unwrap_or_else(|e| e.into_inner());
    eng.register_font_data(bytes)
}
