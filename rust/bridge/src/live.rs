//! Live-Vorschau: führt Befehle auf einer verkleinerten Kopie des Dokuments aus.
//!
//! Das echte Dokument und sein Verlauf bleiben unberührt, bis die App die Schritte mit [`apply`] übernimmt.
//! Schritte sind JSON: `[{"id": "filter.blur.gaussianBlur", "params": {…}, "px": ["radius"]}, …]`.
//! `px` nennt die Parameter in Bildpunkten; sie werden auf die Größe der Kopie umgerechnet.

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
    fn build(main: &Session) -> Result<Self, String> {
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
        if side > MAX_SIDE {
            scale = f64::from(MAX_SIDE) / f64::from(side);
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

fn run_steps(s: &mut Session, steps: Vec<Value>, scale: Option<f64>, key: Option<&str>) -> Result<(), String> {
    for mut step in steps {
        let id = step["id"].as_str().ok_or("Schritt ohne id")?.to_string();
        let mut params = step["params"].take();
        if params.is_null() {
            params = serde_json::json!({});
        }
        if let (Some(k), Some(px)) = (scale, step["px"].as_array()) {
            let keys: Vec<&str> = px.iter().filter_map(Value::as_str).collect();
            scale_keys(&mut params, &keys, k);
        }
        if let (Some(key), Some(m)) = (key, params.as_object_mut()) {
            m.entry("coalesce").or_insert_with(|| key.into());
        }
        s.execute(&id, params).map_err(|e| e.to_string())?;
    }
    Ok(())
}

/// Zeigt, wie das Bild nach `steps` aussähe. `live` wird bei Bedarf (neu) aufgebaut.
pub fn preview(main: &Session, live: &mut Option<Live>, steps: &str) -> Result<Image, String> {
    let steps = parse(steps)?;
    if !live.as_ref().is_some_and(|l| l.fits(main)) {
        *live = None;
        *live = Some(Live::build(main)?);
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
