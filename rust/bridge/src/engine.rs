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

/// Öffnet eine Datei aus Bytes als einziges Dokument und rendert sie bandweise nach RGBA8.
/// Bandweise heißt: nie eine volle Float-Kopie (bei 12 MP wären das ~190 MB).
pub fn open_and_render(session: &mut Session, name: &str, bytes: &[u8]) -> Result<Image, String> {
    // Vorheriges Dokument verwerfen: M2 zeigt genau eins.
    let prefs = session.prefs().clone();
    *session = Session::new();
    session.edit_prefs(|p| *p = prefs);

    photocraft_engine::file_cmds::open_bytes_as(session, name, bytes, None, None).map_err(|e| e.to_string())?;
    let state = session.active().ok_or("Kein Dokument geöffnet")?;
    render_rgba(&state.doc)
}

/// Rendert das ganze Dokument bandweise in vormultipliziertes RGBA8.
pub fn render_rgba(doc: &photocraft_doc::Document) -> Result<Image, String> {
    let rect = doc.bounds();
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
