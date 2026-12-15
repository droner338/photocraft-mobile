//! Live-Vorschau: führt Befehle auf einer verkleinerten Kopie des Dokuments aus.
//!
//! Das echte Dokument und sein Verlauf bleiben unberührt, bis die App die Schritte mit [`apply`] übernimmt.
//! Schritte sind JSON: `[{"id": "filter.blur.gaussianBlur", "params": {…}, "px": ["radius"]}, …]`.
//! `px` nennt die Parameter in Bildpunkten; sie werden auf die Größe der Kopie umgerechnet.
//! `app.place` (siehe [`place`]) setzt die gewählte Ebene an ihren Platz; muss sie dafür schrumpfen,
//! schrumpfen die in `fit` genannten Parameter der folgenden Schritte mit.

use std::sync::Arc;

use photocraft_doc::{DocId, Document, LayerId};
use photocraft_engine::Session;
use serde_json::Value;

use crate::engine::{Image, render_rgba};

/// Längste Seite der Vorschau (etwa die Bildschirmbreite eines Handys).
const MAX_SIDE: u32 = 1280;

/// Verkleinerte Kopie des Dokuments, gültig solange das Original unverändert ist.
pub struct Live {
    source: Arc<Document>,
    active: Option<LayerId>,
    session: Session,
    scale: f64,
}

fn parse(steps: &str) -> Result<Vec<Value>, String> {
    serde_json::from_str(steps).map_err(|e| e.to_string())
}

fn scale_keys(v: &mut Value, keys: &[&str], k: f64) {
    match v {
        Value::Object(m) => {
            for (name, val) in m.iter_mut() {
                match val.as_f64() {
                    Some(n) if keys.contains(&name.as_str()) => *val = Value::from(n * k),
                    _ => scale_keys(val, keys, k),
                }
            }
        }
        Value::Array(a) => a.iter_mut().for_each(|x| scale_keys(x, keys, k)),
        _ => {}
    }
}

impl Live {
    fn build(main: &Session, max_side: u32) -> Result<Self, String> {
        let st = main.active().ok_or("Kein Dokument geöffnet")?;
        let (source, active) = (st.doc.clone(), st.active_layer());
        let fresh = |doc: Document| {
            let mut s = Session::new();
            s.add_document(doc, None);
            s
        };
        let mut doc = Document::clone(&source);
        doc.id = DocId::fresh();
        let (w, h) = (doc.size.width, doc.size.height);
        let mut session = fresh(doc);
        let side = w.max(h).max(1);
        let mut scale = 1.0;
        if side > max_side {
            scale = f64::from(max_side) / f64::from(side);
            let params = serde_json::json!({
                "width": (f64::from(w) * scale).round().max(1.0),
                "height": (f64::from(h) * scale).round().max(1.0),
                "resample": "bilinear",
            });
            session.execute("image.imageSize", params).map_err(|e| e.to_string())?;
            // Neue Sitzung ohne Verlauf, damit die großen Bilddaten nicht festgehalten werden.
            let small = Document::clone(&session.active().ok_or("Vorschau fehlt")?.doc);
            session = fresh(small);
        }
        if let Some(st) = session.active_mut() {
            st.set_active_layer(active);
        }
        Ok(Live { source, active, session, scale })
    }

    fn fits(&self, main: &Session) -> bool {
        main.active().is_some_and(|st| Arc::ptr_eq(&st.doc, &self.source) && st.active_layer() == self.active)
    }

    fn render(&mut self, steps: Vec<Value>) -> Result<Image, String> {
        while self.session.is_enabled("edit.undo") {
            self.session.execute("edit.undo", serde_json::json!({})).map_err(|e| e.to_string())?;
        }
        if let Some(st) = self.session.active_mut() {
            st.set_active_layer(self.active);
        }
        run_steps(&mut self.session, steps, Some(self.scale), None)?;
        render_rgba(&self.session.active().ok_or("Vorschau fehlt")?.doc)
    }
}

/// Dreht die gewählte Ebene um `rotate` Grad, bringt sie auf `width` (Anteil der kurzen Bildseite, optional),
/// verkleinert sie, falls sie nicht ins Bild passt, und rückt sie an ihren Platz.
/// `x`/`y`: `["start"|"center"|"end", Abstand]`, Abstand von der Kante bzw. der Bildmitte als Anteil der kurzen Seite.
/// Ergebnis: um wie viel sie schrumpfen musste (1 = gar nicht).
fn place(s: &mut Session, p: &Value, key: Option<&str>) -> Result<f64, String> {
    fn measure(s: &Session) -> Result<([f64; 4], f64, f64), String> {
        let st = s.active().ok_or("Kein Dokument geöffnet")?;
        let layer = st.active_layer().and_then(|id| st.doc.layer(id)).ok_or("Keine Ebene gewählt")?;
        let b: Vec<f64> = serde_json::from_value(crate::engine::bounds_json(layer)).map_err(|_| "Die Ebene ist leer")?;
        Ok((b.try_into().map_err(|_| "Die Ebene ist leer")?, f64::from(st.doc.size.width), f64::from(st.doc.size.height)))
    }
    let transform = |s: &mut Session, mut v: Value| {
        if let Some(key) = key {
            v["coalesce"] = key.into();
        }
        s.execute("edit.transform", v).map(|_| ()).map_err(|e| e.to_string())
    };
    let rotate = p["rotate"].as_f64().unwrap_or(0.0);
    if rotate.abs() > 0.05 {
        transform(s, serde_json::json!({"rotate": rotate}))?;
    }
    let (b, w, h) = measure(s)?;
    let side = w.min(h);
    let (bw, bh) = ((b[2] - b[0]).max(1.0), (b[3] - b[1]).max(1.0));
    let want = p["width"].as_f64().map_or(1.0, |share| share * side / bw);
    let fit = (w / (bw * want)).min(h / (bh * want)).min(1.0);
    let k = want * fit;
    if (k - 1.0).abs() > 0.002 {
        transform(s, serde_json::json!({"scaleX": k * 100.0, "scaleY": k * 100.0}))?;
    }
    let (b, ..) = measure(s)?;
    let shift = |v: &Value, lo: f64, hi: f64, len: f64| {
        let d = v[1].as_f64().unwrap_or(0.0) * side;
        let to = match v[0].as_str() {
            Some("start") => d,
            Some("end") => len - d - (hi - lo),
            _ => len / 2.0 + d - (hi - lo) / 2.0,
        };
        // Musste sie schrumpfen, füllt sie das Bild fast aus: dann nicht über den Rand schieben.
        let to = if fit < 1.0 { to.min(len - (hi - lo)).max(0.0) } else { to };
        (to - lo).round()
    };
    let (dx, dy) = (shift(&p["x"], b[0], b[2], w), shift(&p["y"], b[1], b[3], h));
    if dx != 0.0 || dy != 0.0 {
        transform(s, serde_json::json!({"dx": dx, "dy": dy}))?;
    }
    Ok(fit)
}

fn run_steps(s: &mut Session, steps: Vec<Value>, scale: Option<f64>, key: Option<&str>) -> Result<(), String> {
    let mut fitted = 1.0;
    for mut step in steps {
        let id = step["id"].as_str().ok_or("Schritt ohne id")?.to_string();
        let mut params = step["params"].take();
        if params.is_null() {
            params = serde_json::json!({});
        }
        for (k, list) in [(scale.unwrap_or(1.0), &step["px"]), (fitted, &step["fit"])] {
            if let (true, Some(list)) = (k != 1.0, list.as_array()) {
                let keys: Vec<&str> = list.iter().filter_map(Value::as_str).collect();
                scale_keys(&mut params, &keys, k);
            }
        }
        if id == "app.place" {
            fitted = place(s, &params, key)?;
            continue;
        }
        if let (Some(key), Some(m)) = (key, params.as_object_mut()) {
            m.entry("coalesce").or_insert_with(|| key.into());
        }
        let id = if id == "app.look" {
            // Fertiger Look (siehe `looks`) als Korrekturebene über der gewählten Ebene.
            let look = params["look"].as_str().and_then(crate::looks::find).ok_or("Diesen Look gibt es nicht")?;
            params.as_object_mut().map(|m| m.remove("look"));
            params["data"] = look.cube().into();
            params["fileName"] = format!("{}.cube", look.id).into();
            "layer.newAdjustmentLayer.colorLookup".to_string()
        } else {
            id
        };
        execute(s, &id, params)?;
    }
    Ok(())
}

/// Gibt freien, aber noch belegten Speicher ans System zurück. Die Engine rechnet ihn sonst als verbraucht
/// und lehnt große Filter ab.
fn purge() {
    #[cfg(target_os = "android")]
    {
        unsafe extern "C" {
            fn mallopt(option: i32, value: i32) -> i32;
        }
        const M_PURGE: i32 = -101;
        const M_PURGE_ALL: i32 = -104; // ab Android 14
        // SAFETY: reine Aufforderung an die Speicherverwaltung, Zeiger bleiben gültig.
        unsafe {
            if mallopt(M_PURGE_ALL, 0) == 0 {
                mallopt(M_PURGE, 0);
            }
        }
    }
}

/// Führt einen Befehl aus. Lehnt die Engine ihn wegen zu wenig Arbeitsspeicher ab, versucht sie es mit
/// immer weniger Rechenkernen: Jeder Kern braucht eigenen Platz. Das dauert länger, gelingt aber.
fn execute(s: &mut Session, id: &str, params: Value) -> Result<(), String> {
    let refused = |e: &str| e.contains("not enough working memory");
    let mut result = s.execute(id, params.clone()).map(|_| ()).map_err(|e| e.to_string());
    for threads in [0, 4, 2, 1] {
        if !result.as_ref().is_err_and(|e| refused(e)) {
            break;
        }
        purge();
        result = if threads == 0 {
            s.execute(id, params.clone()).map(|_| ()).map_err(|e| e.to_string())
        } else {
            let pool = rayon::ThreadPoolBuilder::new().num_threads(threads).stack_size(8 << 20).build().map_err(|e| e.to_string())?;
            pool.install(|| s.execute(id, params.clone()).map(|_| ()).map_err(|e| e.to_string()))
        };
    }
    result
}

/// Zeigt, wie das Bild nach `steps` aussähe. `live` wird bei Bedarf (neu) aufgebaut.
pub fn preview(main: &Session, live: &mut Option<Live>, steps: &str) -> Result<Image, String> {
    let steps = parse(steps)?;
    if !live.as_ref().is_some_and(|l| l.fits(main)) {
        *live = None;
        *live = Some(Live::build(main, MAX_SIDE)?);
    }
    live.as_mut().ok_or("Vorschau fehlt")?.render(steps)
}

/// Kleines Bild vom Ergebnis der `steps`, für die Kacheln der Filterauswahl.
pub fn thumb(main: &Session, live: &mut Option<Live>, steps: &str, side: u32) -> Result<Image, String> {
    let steps = parse(steps)?;
    if !live.as_ref().is_some_and(|l| l.fits(main)) {
        *live = None;
        *live = Some(Live::build(main, side)?);
    }
    live.as_mut().ok_or("Vorschau fehlt")?.render(steps)
}

/// Führt `steps` im echten Dokument aus, als ein Rückgängig-Schritt (nennt ein Schritt selbst `coalesce`, verschmilzt er mit dieser Reihe). Scheitert ein Schritt, bleibt das Dokument, wie es war.
pub fn apply(main: &mut Session, steps: &str) -> Result<Image, String> {
    static N: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    let steps = parse(steps)?;
    let key = format!("apply-{}", N.fetch_add(1, std::sync::atomic::Ordering::Relaxed));
    let before = main.active().map(|st| st.doc.clone()).ok_or("Kein Dokument geöffnet")?;
    if let Err(e) = run_steps(main, steps, None, Some(&key)) {
        if main.active().is_some_and(|st| !Arc::ptr_eq(&st.doc, &before)) {
            let _ = main.execute("edit.undo", serde_json::json!({}));
        }
        return Err(e);
    }
    render_rgba(&main.active().ok_or("Kein Dokument geöffnet")?.doc)
}
