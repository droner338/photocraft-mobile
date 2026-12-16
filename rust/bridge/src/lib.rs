//! JNI-Brücke zwischen der Android-App (Kotlin) und der unveränderten PhotoCraft-Engine.
//!
//! - `engine`: Engine-Thread mit der `Session`, Öffnen und bandweises Rendern
//! - `render`: GPU-Canvas über wgpu/Vulkan (nur Android)

pub mod engine;
pub mod export;
pub mod jpg;
pub mod shrink;
pub mod live;
pub mod looks;
pub mod png;
pub mod stage;
pub mod turn;

/// Schreibt ins Android-Log, Tag „PhotoCraft“ (`prio` 4 = Info, 6 = Fehler).
#[cfg(target_os = "android")]
fn logcat(prio: i32, msg: &str) {
    #[link(name = "log")]
    unsafe extern "C" {
        fn __android_log_write(prio: i32, tag: *const std::ffi::c_char, text: *const std::ffi::c_char) -> i32;
    }
    if let Ok(c) = std::ffi::CString::new(msg.replace('\0', " ")) {
        // SAFETY: beide Zeiger sind gültige, nullterminierte C-Strings für die Dauer des Aufrufs.
        unsafe { __android_log_write(prio, c"PhotoCraft".as_ptr(), c.as_ptr()) };
    }
}

/// Schreibt Panics (auch aus dem Render-Thread) ins Android-Log.
#[cfg(target_os = "android")]
fn install_panic_log() {
    let prev = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        logcat(6, &format!("panic in {}: {info}", std::thread::current().name().unwrap_or("?")));
        prev(info);
    }));
}

#[cfg(not(target_os = "android"))]
fn install_panic_log() {}
#[cfg(target_os = "android")]
mod render;

/// PC-Test: öffnet ein Bild aus Bytes wie die App und gibt `[breite, höhe, argb…]` (nicht vormultipliziert) zurück.
pub fn decode_to_argb(name: &str, bytes: &[u8]) -> Result<Vec<i32>, String> {
    let mut session = photocraft_engine::Session::new();
    let img = engine::open_and_render(&mut session, name, bytes)?;
    let mut out = Vec::with_capacity(2 + img.rgba.len() / 4);
    out.push(img.width as i32);
    out.push(img.height as i32);
    out.extend(argb(&img));
    Ok(out)
}

/// Bildpunkte als ARGB, nicht vormultipliziert.
fn argb(img: &engine::Image) -> impl Iterator<Item = i32> {
    img.rgba.chunks_exact(4).map(|p| {
        let a = u32::from(p[3]);
        let un = |c: u8| if a == 0 { 0 } else { ((u32::from(c) * 255 + a / 2) / a).min(255) };
        ((a << 24) | (un(p[0]) << 16) | (un(p[1]) << 8) | un(p[2])) as i32
    })
}

#[cfg(target_os = "android")]
mod jni_api {
    use std::path::PathBuf;
    use std::sync::mpsc::sync_channel;
    use std::time::Instant;

    use jni::JNIEnv;
    use jni::objects::{JByteArray, JClass, JObject, JString};
    use jni::sys::{jboolean, jfloat, jint, jintArray, jstring};

    use crate::engine;
    use crate::render::{self, Cmd};
    use crate::stage::{DetailResult, Shown, Stage};

    fn throw(env: &mut JNIEnv, msg: &str) {
        let _ = env.throw_new("java/lang/RuntimeException", msg);
    }

    fn string(env: &mut JNIEnv, s: &JString) -> String {
        env.get_string(s).map(Into::into).unwrap_or_default()
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_init(mut env: JNIEnv, _c: JClass, files: JString, cache: JString, memory_limit_mb: jint) {
        let cfg = engine::Config {
            files_dir: PathBuf::from(string(&mut env, &files)),
            cache_dir: PathBuf::from(string(&mut env, &cache)),
            memory_limit_mb: memory_limit_mb.max(0) as u32,
        };
        crate::install_panic_log();
        engine::start(cfg);
    }

    /// Öffnet eine Datei und zeigt sie im Canvas. Ergebnis: `[breite, höhe, millisekunden]`.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_open(mut env: JNIEnv, _c: JClass, name: JString, data: JByteArray) -> jintArray {
        let name = string(&mut env, &name);
        let bytes = match env.convert_byte_array(&data) {
            Ok(b) => b,
            Err(e) => {
                throw(&mut env, &e.to_string());
                return std::ptr::null_mut();
            }
        };
        let start = Instant::now();
        let result = engine::run(move |s| {
            STAGE.with_borrow_mut(|st| st.open(s, &name, &bytes))
        }).and_then(|r| r);
        match result {
            Ok(img) => {
                let info = [img.full.0 as i32, img.full.1 as i32, start.elapsed().as_millis() as i32];
                render::send(Cmd::Original(img.image.reduced(2048)));
                render::send(Cmd::Image(img));
                match env.new_int_array(3) {
                    Ok(arr) => {
                        let _ = env.set_int_array_region(&arr, 0, &info);
                        arr.into_raw()
                    }
                    Err(e) => {
                        throw(&mut env, &e.to_string());
                        std::ptr::null_mut()
                    }
                }
            }
            Err(msg) => {
                throw(&mut env, &msg);
                std::ptr::null_mut()
            }
        }
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_surfaceCreated(env: JNIEnv, _c: JClass, surface: JObject, width: jint, height: jint) {
        // SAFETY: `surface` ist ein gültiges android.view.Surface aus SurfaceHolder.Callback.
        let window = unsafe { ndk::native_window::NativeWindow::from_surface(env.get_raw().cast(), surface.as_raw().cast()) };
        if let Some(window) = window {
            render::send(Cmd::Resize(width.max(1) as u32, height.max(1) as u32));
            render::send(Cmd::Surface(window));
        }
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_surfaceChanged(_env: JNIEnv, _c: JClass, width: jint, height: jint) {
        render::send(Cmd::Resize(width.max(1) as u32, height.max(1) as u32));
    }

    /// Wartet, bis der Renderer die Fläche losgelassen hat; danach darf Android sie zerstören.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_surfaceDestroyed(_env: JNIEnv, _c: JClass) {
        let (tx, rx) = sync_channel(1);
        render::send(Cmd::SurfaceGone(tx));
        let _ = rx.recv_timeout(std::time::Duration::from_secs(2));
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_setView(_env: JNIEnv, _c: JClass, scale: jfloat, ox: jfloat, oy: jfloat) {
        render::send(Cmd::View { scale, ox, oy });
    }

    static LAST_RENDER_MS: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

    fn jstr(env: &mut JNIEnv, s: &str) -> jstring {
        env.new_string(s).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
    }

    /// Ebenen und Verlaufszustand als JSON.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_state(mut env: JNIEnv, _c: JClass) -> jstring {
        let ms = u128::from(LAST_RENDER_MS.load(std::sync::atomic::Ordering::Relaxed));
        match engine::run(move |s| engine::state_json(s, ms)) {
            Ok(json) => jstr(&mut env, &json),
            Err(e) => {
                throw(&mut env, &e);
                std::ptr::null_mut()
            }
        }
    }

    /// Führt einen Engine-Befehl aus (z. B. `layer.setProps`), zeichnet neu und gibt den neuen Zustand als JSON zurück.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_command(mut env: JNIEnv, _c: JClass, id: JString, params: JString) -> jstring {
        let id = string(&mut env, &id);
        let params = string(&mut env, &params);
        let result = engine::run(move |s| {
            let start = Instant::now();
            let redraw = STAGE.with_borrow_mut(|st| st.command(s, &id, &params))?;
            let ms = start.elapsed().as_millis();
            Ok::<_, String>((redraw, ms))
        })
        .and_then(|r| r);
        match result {
            Ok((redraw, ms)) => {
                match redraw {
                    Shown::Nothing => {}
                    Shown::Region(p) => render::send(Cmd::Patch(p)),
                    Shown::Full(img) => render::send(Cmd::Image(img)),
                }
                LAST_RENDER_MS.store(ms as u64, std::sync::atomic::Ordering::Relaxed);
                Java_app_photocraft_mobile_NativeEngine_state(env, _c)
            }
            Err(e) => {
                throw(&mut env, &e);
                std::ptr::null_mut()
            }
        }
    }

    thread_local! {
        /// Verkleinerte Kopien für Anzeige und Vorschau; lebt nur auf dem Engine-Thread.
        static STAGE: std::cell::RefCell<Stage> = std::cell::RefCell::new(Stage::default());
    }

    /// Zeigt das Ergebnis der Schritte (JSON, siehe `live`), ohne das Dokument zu ändern.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_preview(mut env: JNIEnv, _c: JClass, steps: JString) {
        let steps = string(&mut env, &steps);
        match engine::run(move |s| STAGE.with_borrow_mut(|st| st.preview(s, &steps))).and_then(|r| r) {
            Ok(img) => render::send(Cmd::Preview(Some(img))),
            Err(e) => throw(&mut env, &e),
        }
    }

    /// Kleines Bild vom Ergebnis der Schritte: `[breite, höhe, argb…]`.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_thumb(mut env: JNIEnv, _c: JClass, steps: JString, side: jint) -> jintArray {
        let steps = string(&mut env, &steps);
        let result = engine::run(move |s| STAGE.with_borrow_mut(|st| st.thumb(s, &steps, side.clamp(16, 512) as u32))).and_then(|r| r);
        let data = result.map(|img| {
            let mut out = vec![img.width as i32, img.height as i32];
            // Android-Bitmaps erwarten über `createBitmap(int[])` nicht vormultiplizierte Werte.
            out.extend(crate::argb(&img));
            out
        });
        match data.and_then(|d| {
            let arr = env.new_int_array(d.len() as i32).map_err(|e| e.to_string())?;
            env.set_int_array_region(&arr, 0, &d).map_err(|e| e.to_string())?;
            Ok(arr.into_raw())
        }) {
            Ok(arr) => arr,
            Err(e) => {
                throw(&mut env, &e);
                std::ptr::null_mut()
            }
        }
    }

    /// Bei großen Bildern: den Ausschnitt in voller Schärfe zeigen. 0 = nicht nötig, 1 = wird noch gerechnet, 2 = zu sehen.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_detail(mut env: JNIEnv, _c: JClass, x0: jint, y0: jint, x1: jint, y1: jint, zoom: jfloat) -> jint {
        match engine::run(move |s| STAGE.with_borrow_mut(|st| st.detail(s, (x0, y0, x1, y1), f64::from(zoom)))).and_then(|r| r) {
            Ok(DetailResult::NotNeeded) => {
                render::send(Cmd::Detail(None));
                0
            }
            Ok(DetailResult::Working) => 1,
            Ok(DetailResult::Ready(d)) => {
                render::send(Cmd::Detail(Some(d)));
                2
            }
            Err(e) => {
                throw(&mut env, &e);
                0
            }
        }
    }

    /// Hebt die Ebene an, damit [moveLift] sie ohne Neurechnen bewegen kann. `false`: geht bei dieser nicht.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_lift(mut env: JNIEnv, _c: JClass, layer: jni::sys::jlong, zoom: jfloat) -> jni::sys::jboolean {
        match engine::run(move |s| STAGE.with_borrow_mut(|st| st.lift(s, photocraft_doc::LayerId(layer as u64), f64::from(zoom)))).and_then(|r| r) {
            Ok(None) => 0,
            Ok(Some(l)) => {
                render::send(Cmd::Lift(l));
                1
            }
            Err(e) => {
                throw(&mut env, &e);
                0
            }
        }
    }

    /// Schreibt das fertige Bild (`png`, `jpg`, `photo`, `compact`) in die offene Datei `fd`. Blockiert. 0: Als JPG geht es
    /// nicht (durchsichtig), es wurde nichts geschrieben.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_export(mut env: JNIEnv, _c: JClass, fd: jint, ext: JString, quality: jint, date: JString, zone: JString) -> jboolean {
        use std::io::Write;
        use std::os::fd::BorrowedFd;
        let (ext, date, zone) = (string(&mut env, &ext), string(&mut env, &date), string(&mut env, &zone));
        let start = Instant::now();
        let result = engine::run(move |s| STAGE.with_borrow_mut(|st| st.export(s, &ext, Some(f64::from(quality)), &date, &zone))).and_then(|r| r).and_then(|bytes| {
            let Some(bytes) = bytes else { return Ok(false) };
            let ready = start.elapsed().as_millis();
            // SAFETY: Kotlin hält die Datei offen, bis dieser Aufruf zurückkehrt.
            let file = unsafe { BorrowedFd::borrow_raw(fd) }.try_clone_to_owned().map_err(|e| e.to_string())?;
            std::fs::File::from(file).write_all(&bytes).map_err(|e| e.to_string())?;
            crate::logcat(4, &format!("Speichern: {ready} ms gerechnet, {} ms gesamt, {} MB", start.elapsed().as_millis(), bytes.len() >> 20));
            Ok(true)
        });
        match result {
            Ok(written) => u8::from(written),
            Err(e) => {
                throw(&mut env, &e);
                0
            }
        }
    }

    /// Zeigt die angehobene Ebene in neuer Lage (Abbildung wie `matrix` bei `edit.transform`); gilt bis zum nächsten Bild.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_moveLift(_env: JNIEnv, _c: JClass, a: jfloat, b: jfloat, c: jfloat, d: jfloat, e: jfloat, f: jfloat) {
        render::send(Cmd::LiftMove(Some([a, b, c, d, e, f])));
    }

    /// Legt die angehobene Ebene wieder ab: zu sehen ist das Bild, wie es ist.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_dropLift(_env: JNIEnv, _c: JClass) {
        render::send(Cmd::LiftMove(None));
    }

    /// Offene Effekte schon im Hintergrund rechnen. Kehrt sofort zurück.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_warm(_env: JNIEnv, _c: JClass) {
        let _ = engine::run(move |s| STAGE.with_borrow_mut(|st| st.warm(s)));
    }

    /// Vorschau wegnehmen: das echte Bild ist wieder zu sehen.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_clearPreview(_env: JNIEnv, _c: JClass) {
        render::send(Cmd::Preview(None));
    }

    /// Führt die Schritte im Dokument aus (ein Rückgängig-Schritt) und gibt den neuen Zustand als JSON zurück.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_apply(mut env: JNIEnv, _c: JClass, steps: JString) -> jstring {
        let steps = string(&mut env, &steps);
        match engine::run(move |s| STAGE.with_borrow_mut(|st| st.apply(s, &steps))).and_then(|r| r) {
            Ok(img) => {
                render::send(Cmd::Image(img));
                Java_app_photocraft_mobile_NativeEngine_state(env, _c)
            }
            Err(e) => {
                render::send(Cmd::Preview(None));
                throw(&mut env, &e);
                std::ptr::null_mut()
            }
        }
    }

    /// `on`: das Bild, wie es beim Öffnen war, statt des bearbeiteten zeigen.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_compare(_env: JNIEnv, _c: JClass, on: jni::sys::jboolean) {
        render::send(Cmd::Compare(on != 0));
    }

    /// Abfrage ohne Neuzeichnen, Ergebnis als JSON.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_query(mut env: JNIEnv, _c: JClass, id: JString, params: JString) -> jstring {
        let id = string(&mut env, &id);
        let params = string(&mut env, &params);
        match engine::run(move |s| STAGE.with_borrow_mut(|st| st.query(s, &id, &params))).and_then(|r| r) {
            Ok(json) => jstr(&mut env, &json),
            Err(e) => {
                throw(&mut env, &e);
                std::ptr::null_mut()
            }
        }
    }

    /// Schriftdatei registrieren; Ergebnis: JSON-Liste der Familiennamen (leer = ungültig).
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_registerFont(mut env: JNIEnv, _c: JClass, bytes: JByteArray) -> jstring {
        let data = match env.convert_byte_array(&bytes) {
            Ok(d) => d,
            Err(e) => {
                throw(&mut env, &e.to_string());
                return std::ptr::null_mut();
            }
        };
        match std::panic::catch_unwind(move || engine::register_font(data)) {
            Ok(families) => jstr(&mut env, &serde_json::to_string(&families).unwrap_or_else(|_| "[]".into())),
            Err(_) => jstr(&mut env, "[]"),
        }
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_blendModes(mut env: JNIEnv, _c: JClass) -> jstring {
        jstr(&mut env, &engine::blend_modes_json())
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_photocraft_mobile_NativeEngine_status(env: JNIEnv, _c: JClass) -> jstring {
        env.new_string(render::status()).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
    }
}
