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

/// So beginnt der Name der Effektebene.
pub(crate) const FX_LAYER: &str = "Effekte [";

/// Längste Seite der Vorschau (etwa die Bildschirmbreite eines Handys).
pub(crate) const MAX_SIDE: u32 = 1280;

/// Verkleinerte Kopie des Dokuments, gültig solange das Original unverändert ist.
pub struct Live {
    source: Arc<Document>,
    active: Option<LayerId>,
    session: Session,
    scale: f64,
}

pub(crate) fn parse(steps: &str) -> Result<Vec<Value>, String> {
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

/// Parameter in Bildpunkten bei Befehlen, die sie nicht selbst in `px` nennen.
fn px_of(id: &str) -> &'static [&'static str] {
    match id {
        "type.create" => &["x", "y", "size"],
        "paint.stroke" => &["size"],
        "edit.transform" => &["dx", "dy"],
        _ if id.starts_with("layer.layerStyle.") => &["size", "distance"],
        _ => &[],
    }
}

impl Live {
    /// Verkleinert `from` auf höchstens `max_side`. `scale`: Größe von `from` im Verhältnis zum Original `source`.
    pub(crate) fn build(from: &Document, source: Arc<Document>, active: Option<LayerId>, max_side: u32, mut scale: f64) -> Result<Self, String> {
        let side = from.size.width.max(from.size.height).max(1);
        let doc = if side > max_side {
            let k = f64::from(max_side) / f64::from(side);
            scale *= k;
            shrunk(from, k)?
        } else {
            Document::clone(from)
        };
        let mut session = fresh(doc);
        session.set_active_layer(active);
        Ok(Live { source, active, session, scale })
    }

    pub(crate) fn fits(&self, main: &Session) -> bool {
        main.active().is_some_and(|st| Arc::ptr_eq(&st.doc, &self.source) && st.active_layer() == self.active)
    }

    pub(crate) fn render(&mut self, steps: Vec<Value>) -> Result<Image, String> {
        while self.session.is_enabled("edit.undo") {
            self.session.execute("edit.undo", serde_json::json!({})).map_err(|e| e.to_string())?;
        }
        self.session.set_active_layer(self.active);
        run_steps(&mut self.session, steps, Some(self.scale), None, None)?;
        render_rgba(&self.session.active().ok_or("Vorschau fehlt")?.doc)
    }
}

/// Eigene Sitzung nur für dieses Dokument.
pub(crate) fn fresh(mut doc: Document) -> Session {
    doc.id = DocId::fresh();
    let mut s = Session::new();
    s.add_document(doc, None);
    s
}

/// Auf das `k`-Fache verkleinerte Kopie, ohne Verlauf (der hielte die großen Bilddaten fest).
pub(crate) fn shrunk(doc: &Document, k: f64) -> Result<Document, String> {
    let to = |v: u32| (f64::from(v) * k).round().max(1.0);
    let mut s = fresh(Document::clone(doc));
    execute(&mut s, "image.imageSize", serde_json::json!({"width": to(doc.size.width), "height": to(doc.size.height), "resample": "bilinear"}))?;
    Ok(Document::clone(&s.active().ok_or("Vorschau fehlt")?.doc))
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

/// Führt die Schritte aus; Längen in Bildpunkten werden mit `scale` umgerechnet.
/// Mit `later` werden Schritte mit `"bake": true` nicht ausgeführt, sondern mit ihrer Ebene dort gesammelt, und die
/// Effektebene bekommt ein Leerzeichen ans Ende ihres Namens: Ihre Bildpunkte fehlen noch.
pub(crate) fn run_steps(s: &mut Session, steps: Vec<Value>, scale: Option<f64>, key: Option<&str>, mut later: Option<&mut Vec<(u64, Value)>>) -> Result<(), String> {
    let mut fitted = 1.0;
    for mut step in steps {
        let id = step["id"].as_str().ok_or("Schritt ohne id")?.to_string();
        let mut params = step["params"].take();
        if params.is_null() {
            params = serde_json::json!({});
        }
        if let Some(later) = later.as_mut() {
            if step["bake"] == true {
                let layer = s.active().and_then(|st| st.active_layer()).ok_or("Keine Ebene gewählt")?;
                later.push((layer.0, serde_json::json!({"id": id, "params": params, "px": step["px"]})));
                continue;
            }
            if let (false, "layer.setProps", Some(name)) = (later.is_empty(), id.as_str(), params["name"].as_str()) {
                if name.starts_with(FX_LAYER) && !name.ends_with(' ') {
                    params["name"] = format!("{name} ").into();
                }
            }
        }
        if let Some(k) = scale.filter(|k| *k != 1.0) {
            let own: Vec<&str> = step["px"].as_array().into_iter().flatten().filter_map(Value::as_str).collect();
            let rest: Vec<&str> = px_of(&id).iter().copied().filter(|n| !own.contains(n)).collect();
            scale_keys(&mut params, &rest, k);
            // `matrix` ist [a, b, c, d, e, f]; nur die Verschiebung hängt von der Größe ab.
            for v in params.get_mut("matrix").and_then(Value::as_array_mut).into_iter().flatten().skip(4) {
                *v = Value::from(v.as_f64().unwrap_or(0.0) * k);
            }
            if id == "paint.stroke" {
                // Punkte sind [x, y, Druck].
                for p in params["points"].as_array_mut().into_iter().flatten() {
                    for v in p.as_array_mut().into_iter().flatten().take(2) {
                        *v = Value::from(v.as_f64().unwrap_or(0.0) * k);
                    }
                }
            }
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
pub(crate) fn execute(s: &mut Session, id: &str, params: Value) -> Result<(), String> {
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

/// Führt `steps` im echten Dokument aus, als ein Rückgängig-Schritt (nennt ein Schritt selbst `coalesce`, verschmilzt er mit dieser Reihe).
/// Scheitert ein Schritt, bleibt das Dokument, wie es war. `later` siehe [`run_steps`].
pub(crate) fn apply(main: &mut Session, steps: Vec<Value>, later: Option<&mut Vec<(u64, Value)>>) -> Result<(), String> {
    static N: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    let key = format!("apply-{}", N.fetch_add(1, std::sync::atomic::Ordering::Relaxed));
    let before = main.active().map(|st| st.doc.clone()).ok_or("Kein Dokument geöffnet")?;
    let result = run_steps(main, steps, None, Some(&key), later);
    if result.is_err() && main.active().is_some_and(|st| !Arc::ptr_eq(&st.doc, &before)) {
        let _ = main.execute("edit.undo", serde_json::json!({}));
    }
    result
}
