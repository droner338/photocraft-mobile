//! Was die App zeigt: Anzeigebild, Live-Vorschau, Kacheln – und der schnelle Weg für sehr große Bilder.
//!
//! Ab [`BIG`] Bildpunkten wird nicht mehr das ganze Bild gezeichnet, sondern eine kleine Kopie, die jede
//! Änderung mitmacht ([`Proxy`]). Reingezoomt liefert [`Stage::detail`] den sichtbaren Ausschnitt in voller Schärfe.
//! Bildfilter (Schritte mit `"bake": true`) laufen dann zuerst nur auf der Kopie; im echten Bild werden sie erst
//! gerechnet, wenn sie gebraucht werden: beim Reinzoomen (im Hintergrund), Speichern oder Drehen/Zuschneiden.
//! So eine Ebene erkennt man am Leerzeichen am Ende ihres Namens, auch nach dem Wiederherstellen aus einer PSD.

use std::collections::HashMap;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{Receiver, sync_channel};

use photocraft_doc::{Document, Layer, LayerId, Rect};
use photocraft_engine::Session;
use serde_json::{Value, json};

use crate::engine::{self, Image, Patch, Redraw, render_rgba, render_small};
use crate::live::{self, Live, fresh};

/// Ab so vielen Bildpunkten gilt der schnelle Weg.
const BIG: u64 = 13_000_000;
/// Längste Seite der Anzeige-Kopie; reicht eingepasst für jeden Handybildschirm.
const SIDE: u32 = 2560;
/// Größter Ausschnitt, der für die Anzeige voll gerechnet wird.
const DETAIL: u64 = 40_000_000;
/// Bis zu dieser Größe kommt der scharfe Ausschnitt gleich mit jeder Änderung.
const QUICK: u64 = 8_000_000;
/// So viele Stände bleiben für sofortiges Rückgängig liegen.
const KEEP: usize = 8;

/// Anzeigebild; `full` ist die Größe des Dokuments, das Bild selbst kann kleiner sein.
pub struct Frame {
    pub image: Image,
    pub full: (u32, u32),
    /// Dazu gleich der scharfe Ausschnitt, wenn reingezoomt ist.
    pub detail: Option<Detail>,
}

pub enum Shown {
    Nothing,
    Region(Patch),
    Full(Frame),
}

/// Scharfer Ausschnitt: `image` gehört im Dokument in das Rechteck `rect`.
pub struct Detail {
    pub rect: Rect,
    pub image: Image,
}

pub enum DetailResult {
    /// Die Anzeige ist hier schon scharf genug, oder der Ausschnitt ist zu groß.
    NotNeeded,
    /// Effekte werden noch im Hintergrund gerechnet; gleich noch einmal fragen.
    Working,
    Ready(Detail),
}

/// Eine zum Ziehen angehobene Ebene: `under` ist das Bild ohne sie (nur dort, wo sie liegt), `sprite` sie allein.
pub struct Lift {
    pub under: Option<Detail>,
    pub sprite: Detail,
}

/// Kleine Kopie eines Dokumentstands mit denselben Ebenen-Nummern.
struct Proxy {
    source: Arc<Document>,
    small: Arc<Document>,
    scale: f64,
}

struct Baking {
    layer: u64,
    result: Receiver<Result<Document, String>>,
    cancel: Arc<AtomicBool>,
}

#[derive(Default)]
pub struct Stage {
    proxies: Vec<Proxy>,
    live: Option<Live>,
    thumb: Option<Live>,
    /// Noch nicht gerechnete Bildfilter je Effektebene.
    pending: HashMap<u64, Vec<Value>>,
    /// Zuletzt fertig gerechnete Effektebene.
    baked: Option<(u64, Layer)>,
    baking: Option<Baking>,
    /// Effektebene, die sich im Hintergrund nicht rechnen ließ; beim Speichern wird es noch einmal versucht.
    failed: Option<u64>,
    /// Zuletzt gezeigter scharfer Ausschnitt.
    last: Option<(Rect, f64)>,
}

pub fn is_big(doc: &Document) -> bool {
    u64::from(doc.size.width) * u64::from(doc.size.height) > BIG
}

fn current(main: &Session) -> Result<(Arc<Document>, Option<LayerId>), String> {
    let st = main.active().ok_or("Kein Dokument geöffnet")?;
    Ok((st.doc.clone(), st.active_layer()))
}

fn is_unbaked(l: &Layer) -> bool {
    l.name.starts_with(live::FX_LAYER) && l.name.ends_with(' ')
}

fn is_adjustment(l: &Layer) -> bool {
    matches!(l.content, photocraft_doc::LayerContent::Adjustment(_))
}

/// Wendet Bildfilter auf eine einzelne Ebene an, unabhängig von allem, was sonst im Dokument liegt.
/// Ergebnis: ein Dokument, das nur noch diese Ebene enthält.
fn bake(doc: &Document, id: LayerId, steps: &[Value], scale: Option<f64>, cancel: Option<&AtomicBool>) -> Result<Document, String> {
    let layer = doc.layer(id).ok_or("Effektebene fehlt")?;
    let mut only = Layer::clone(layer);
    (only.visible, only.opacity, only.fill_opacity, only.clipped, only.mask, only.vector_mask) = (true, 1.0, 1.0, false, None, None);
    only.blend = photocraft_color::BlendMode::Normal;
    let mut d = Document::clone(doc);
    d.layers = vec![only].into();
    d.selection = None;
    let mut s = fresh(d);
    s.set_active_layer(Some(id));
    for step in steps {
        if cancel.is_some_and(|c| c.load(Ordering::Relaxed)) {
            return Err("abgebrochen".into());
        }
        live::run_steps(&mut s, vec![step.clone()], scale, None, None)?;
    }
    Ok(Document::clone(&current(&s)?.0))
}

/// Setzt die gerechneten Bildpunkte in die Effektebene ein; Deckkraft, Maske und Name bleiben.
fn put_pixels(doc: &mut Document, id: LayerId, from: &Layer) -> Result<(), String> {
    let l = doc.layer_mut(id).ok_or("Effektebene fehlt")?;
    l.content = from.content.clone();
    l.name.truncate(l.name.trim_end().len());
    Ok(())
}

/// Gibt den Ebenen von `small` die Nummern aus `main`. `false`: die beiden passen nicht zusammen.
fn align(main: &[Layer], small: &mut [Layer]) -> bool {
    main.len() == small.len()
        && main.iter().zip(small).all(|(m, s)| {
            if m.content.kind_name() != s.content.kind_name() || m.visible != s.visible {
                return false;
            }
            s.id = m.id;
            s.name.clone_from(&m.name);
            match (m.children(), s.children_mut()) {
                (Some(a), Some(b)) => align(a, b),
                (None, None) => true,
                _ => false,
            }
        })
}

impl Proxy {
    fn image(&self) -> Result<Frame, String> {
        Ok(Frame { image: render_rgba(&self.small)?, full: (self.source.size.width, self.source.size.height), detail: None })
    }
}

impl Stage {
    /// Die kleine Kopie des aktuellen Stands; fehlt sie, wird sie aus dem großen Bild gebaut.
    fn proxy(&mut self, main: &Session) -> Result<&Proxy, String> {
        let source = current(main)?.0;
        if let Some(i) = self.proxies.iter().position(|p| Arc::ptr_eq(&p.source, &source)) {
            let p = self.proxies.remove(i);
            self.proxies.push(p);
        } else {
            let (w, h) = (source.size.width, source.size.height);
            let scale = f64::from(SIDE) / f64::from(w.max(h));
            let mut small = live::shrunk(&source, scale)?;
            let open: Vec<LayerId> = small.walk().into_iter().filter(|(_, _, l)| is_unbaked(l)).map(|(_, _, l)| l.id).collect();
            for id in open {
                if let Some(steps) = self.pending.get(&id.0) {
                    let name = small.layer(id).map(|l| l.name.clone()).unwrap_or_default();
                    let done = bake(&small, id, steps, Some(scale), None)?;
                    put_pixels(&mut small, id, &done.layers[0])?;
                    if let Some(l) = small.layer_mut(id) {
                        l.name = name;
                    }
                }
            }
            self.keep(Proxy { source, small: Arc::new(small), scale });
        }
        self.proxies.last().ok_or_else(|| "Vorschau fehlt".to_string())
    }

    fn keep(&mut self, p: Proxy) {
        self.proxies.push(p);
        if self.proxies.len() > KEEP {
            self.proxies.remove(0);
        }
    }

    /// Macht `steps` auf der Kopie des Stands `before` nach, statt sie neu aus dem großen Bild zu bauen.
    fn advance(&mut self, main: &Session, before: &Arc<Document>, active: Option<LayerId>, steps: Vec<Value>) {
        let Ok((source, _)) = current(main) else { return };
        let Some(p) = self.proxies.iter().find(|p| Arc::ptr_eq(&p.source, before)) else { return };
        if source.size != before.size || steps.iter().any(|s| s["id"].as_str().is_some_and(|id| id.starts_with("image."))) || steps.iter().any(|s| s["id"] == "file.placeEmbedded") {
            return; // wird bei Bedarf frisch gebaut
        }
        let (scale, mut s) = (p.scale, fresh(Document::clone(&p.small)));
        s.set_active_layer(active);
        if live::run_steps(&mut s, steps, Some(scale), None, None).is_err() {
            return;
        }
        let Ok((doc, _)) = current(&s) else { return };
        let mut small = Document::clone(&doc);
        if align(&source.layers, &mut small.layers) {
            self.keep(Proxy { source, small: Arc::new(small), scale });
        }
    }

    fn frame(&mut self, main: &Session) -> Result<Frame, String> {
        let doc = current(main)?.0;
        if is_big(&doc) {
            let mut f = self.proxy(main)?.image()?;
            let quick = self.last.filter(|(r, _)| u64::from(r.width()) * u64::from(r.height()) <= QUICK && doc.bounds().intersect(r) == *r);
            if let (Some((rect, zoom)), true) = (quick, self.unbaked(&doc).iter().all(|id| self.is_baked(*id))) {
                f.detail = Some(self.sharp(&doc, rect, zoom)?);
            }
            return Ok(f);
        }
        Ok(Frame { image: render_rgba(&doc)?, full: (doc.size.width, doc.size.height), detail: None })
    }

    /// Wie das Anzeigebild aussieht, wenn es ganz neu aus dem Dokument entsteht (für Tests).
    pub fn rebuilt(&mut self, main: &Session) -> Result<Frame, String> {
        self.proxies.clear();
        self.frame(main)
    }

    pub fn open(&mut self, main: &mut Session, name: &str, bytes: &[u8]) -> Result<Frame, String> {
        self.clear();
        engine::open(main, name, bytes)?;
        self.frame(main)
    }

    fn clear(&mut self) {
        if let Some(b) = &self.baking {
            b.cancel.store(true, Ordering::Relaxed);
        }
        *self = Stage::default();
    }

    fn small(&mut self, main: &Session, side: u32) -> Result<Live, String> {
        let (source, active) = current(main)?;
        if is_big(&source) {
            let p = self.proxy(main)?;
            return Live::build(&p.small, source, active, side, p.scale);
        }
        Live::build(&source.clone(), source, active, side, 1.0)
    }

    /// Zeigt, wie das Bild nach `steps` aussähe.
    pub fn preview(&mut self, main: &Session, steps: &str) -> Result<Image, String> {
        let steps = live::parse(steps)?;
        if !self.live.as_ref().is_some_and(|l| l.fits(main)) {
            self.live = None;
            self.live = Some(self.small(main, live::MAX_SIDE)?);
        }
        self.live.as_mut().ok_or("Vorschau fehlt")?.render(steps)
    }

    /// Kleines Bild vom Ergebnis der `steps`, für die Kacheln der Filterauswahl.
    pub fn thumb(&mut self, main: &Session, steps: &str, side: u32) -> Result<Image, String> {
        let steps = live::parse(steps)?;
        if !self.thumb.as_ref().is_some_and(|l| l.fits(main)) {
            self.thumb = None;
            self.thumb = Some(self.small(main, side)?);
        }
        self.thumb.as_mut().ok_or("Vorschau fehlt")?.render(steps)
    }

    /// Führt `steps` im Dokument aus, als ein Rückgängig-Schritt.
    pub fn apply(&mut self, main: &mut Session, steps: &str) -> Result<Frame, String> {
        let (before, active) = current(main)?;
        let steps = live::parse(steps)?;
        if !is_big(&before) {
            live::apply(main, steps, None)?;
            return self.frame(main);
        }
        self.proxy(main)?;
        let mut later = Vec::new();
        live::apply(main, steps.clone(), Some(&mut later))?;
        if !later.is_empty() {
            if let Some(b) = self.baking.take() {
                b.cancel.store(true, Ordering::Relaxed);
            }
            for (layer, step) in later {
                self.pending.entry(layer).or_default().push(step);
            }
        }
        self.advance(main, &before, active, steps);
        self.frame(main)
    }

    /// Führt einen einzelnen Befehl aus und sagt, was neu zu zeichnen ist.
    pub fn command(&mut self, main: &mut Session, id: &str, params: &str) -> Result<Shown, String> {
        let before = current(main);
        let history = matches!(id, "edit.undo" | "edit.redo");
        if !history && !before.as_ref().is_ok_and(|(d, _)| is_big(d)) {
            let redraw = engine::command(main, id, params)?;
            let Ok((doc, _)) = current(main) else {
                self.clear();
                return Ok(Shown::Nothing);
            };
            return Ok(match redraw {
                Redraw::Nothing => Shown::Nothing,
                Redraw::Region(p) => Shown::Region(p),
                Redraw::Full(image) => Shown::Full(Frame { image, full: (doc.size.width, doc.size.height), detail: None }),
            });
        }
        let (before, active) = before?;
        let params: Value = if params.trim().is_empty() { json!({}) } else { serde_json::from_str(params).map_err(|e| e.to_string())? };
        if id.starts_with("image.") {
            self.settle(main)?;
        }
        if history || !crate::turn::turn(main, id)? {
            live::execute(main, id, params.clone())?;
        }
        let Ok((after, _)) = current(main) else {
            self.clear();
            return Ok(Shown::Nothing);
        };
        if Arc::ptr_eq(&before, &after) {
            return Ok(Shown::Nothing);
        }
        if !history {
            self.advance(main, &before, active, vec![json!({"id": id, "params": params})]);
        }
        Ok(Shown::Full(self.frame(main)?))
    }

    pub fn query(&mut self, main: &mut Session, id: &str, params: &str) -> Result<String, String> {
        if id != "file.saveACopy" {
            return engine::query(main, id, params);
        }
        let mut p: Value = serde_json::from_str(params).map_err(|e| e.to_string())?;
        // Zwischensicherung: Effekte nicht rechnen, die App holt das nach dem Wiederherstellen nach.
        let draft = p.as_object_mut().and_then(|m| m.remove("draft")).is_some_and(|v| v == true);
        let doc = current(main)?.0;
        if draft || !self.has_unbaked(&doc) {
            return engine::query(main, id, &p.to_string());
        }
        let full = self.finished(&doc)?;
        engine::query(&mut fresh(full), id, &p.to_string())
    }

    /// Fertige Bilddatei (`png`, `jpg`, `photo` oder `compact`) mit neuem Aufnahmedatum, siehe [`crate::export::encode`].
    pub fn export(&mut self, main: &Session, ext: &str, quality: Option<f64>, date: &str, zone: &str) -> Result<Option<Vec<u8>>, String> {
        let doc = current(main)?.0;
        let full = if self.has_unbaked(&doc) { Arc::new(self.finished(&doc)?) } else { doc };
        crate::export::encode(&full, ext, quality, date, zone)
    }

    fn unbaked(&self, doc: &Document) -> Vec<LayerId> {
        doc.walk().into_iter().filter(|(_, _, l)| is_unbaked(l) && self.pending.contains_key(&l.id.0)).map(|(_, _, l)| l.id).collect()
    }

    fn has_unbaked(&self, doc: &Document) -> bool {
        !self.unbaked(doc).is_empty()
    }

    /// Holt ein fertiges Ergebnis aus dem Hintergrund ab; mit `wait` wird darauf gewartet.
    fn collect(&mut self, wait: bool) {
        let Some(b) = &self.baking else { return };
        let r = if wait { b.result.recv().map_err(|_| ()) } else {
            match b.result.try_recv() {
                Ok(r) => Ok(r),
                Err(std::sync::mpsc::TryRecvError::Empty) => return,
                Err(_) => Err(()),
            }
        };
        match r {
            Ok(Ok(doc)) => self.baked = doc.layers.first().map(|l| (b.layer, l.clone())),
            _ => self.failed = Some(b.layer),
        }
        self.baking = None;
    }

    /// Das Dokument mit allen Effekten in voller Auflösung.
    fn finished(&mut self, doc: &Document) -> Result<Document, String> {
        let mut out = Document::clone(doc);
        for id in self.unbaked(doc) {
            if self.baking.as_ref().is_some_and(|b| b.layer == id.0) {
                self.collect(true);
            }
            if self.baked.as_ref().is_none_or(|(l, _)| *l != id.0) {
                self.baked = None; // Speicher vorher freigeben
                let done = bake(doc, id, &self.pending[&id.0], None, None)?;
                self.baked = Some((id.0, done.layers[0].clone()));
            }
            if let Some((_, l)) = &self.baked {
                put_pixels(&mut out, id, l)?;
            }
        }
        Ok(out)
    }

    /// Rechnet offene Effekte fest ins Dokument, bevor es gedreht oder zugeschnitten wird.
    fn settle(&mut self, main: &mut Session) -> Result<(), String> {
        let doc = current(main)?.0;
        if self.has_unbaked(&doc) {
            let full = self.finished(&doc)?;
            let full = Arc::new(full);
            *main.active_mut().ok_or("Kein Dokument geöffnet")?.doc_mut() = full.clone();
            for p in self.proxies.iter_mut().filter(|p| Arc::ptr_eq(&p.source, &doc)) {
                p.source = full.clone();
            }
        }
        Ok(())
    }

    /// Hebt eine Ebene an, damit der Renderer sie beim Ziehen allein bewegen kann; `zoom` wie bei [`Self::detail`].
    /// `None`: Sie lässt sich nicht getrennt zeigen (Füllmethode, Maske …).
    pub fn lift(&mut self, main: &Session, id: LayerId, zoom: f64) -> Result<Option<Lift>, String> {
        let doc = current(main)?.0;
        let Some(at) = doc.layers.iter().position(|l| l.id == id) else { return Ok(None) };
        let layer = &doc.layers[at];
        let Ok([x0, y0, x1, y1]) = serde_json::from_value::<[f32; 4]>(engine::bounds_json(layer)) else { return Ok(None) };
        let above = &doc.layers[at + 1..];
        if layer.blend != photocraft_color::BlendMode::Normal
            || layer.clipped
            || layer.mask.is_some()
            || above.first().is_some_and(|l| l.clipped)
        {
            return Ok(None);
        }
        // Reingezoomt aus dem scharfen Bild, sonst reicht bei großen Bildern die Anzeige-Kopie.
        let sharp = self.last.is_some() && self.unbaked(&doc).iter().all(|id| self.is_baked(*id));
        let (source, scale) = if !is_big(&doc) {
            (doc.clone(), 1.0)
        } else if sharp {
            (Arc::new(self.finished(&doc)?), 1.0)
        } else {
            let p = self.proxy(main)?;
            (p.small.clone(), p.scale)
        };
        let n = (scale / zoom).floor().max(1.0) as u32;
        let m = photocraft_compose::effects::margin(source.layer(id).ok_or("Ebene fehlt")?) + 2;
        let k = scale as f32;
        let area = Rect::new((x0 * k).floor() as i32 - m, (y0 * k).floor() as i32 - m, (x1 * k).ceil() as i32 + m, (y1 * k).ceil() as i32 + m);
        let full = |r: Rect| {
            let up = |v: i32| (f64::from(v) / scale).round() as i32;
            Rect::new(up(r.x0), up(r.y0), up(r.x1), up(r.y1))
        };
        let mut alone = Document::clone(&source);
        let mut without = Document::clone(&source);
        // Farbkorrekturen darüber färben auch die Ebene.
        alone.layers.iter_mut().enumerate().for_each(|(i, l)| l.visible &= i == at || (i > at && is_adjustment(l)));
        without.layers.iter_mut().filter(|l| l.id == id).for_each(|l| l.visible = false);
        let on = area.intersect(&source.bounds());
        let under = if on.width() < n || on.height() < n {
            None
        } else {
            let (r, image) = render_small(&without, on, n)?;
            Some(Detail { rect: full(r), image })
        };
        let (r, image) = render_small(&alone, area, n)?;
        Ok(Some(Lift { under, sprite: Detail { rect: full(r), image } }))
    }

    /// Rechnet offene Effekte schon im Hintergrund, damit das Speichern nicht darauf warten muss.
    pub fn warm(&mut self, main: &Session) -> Result<(), String> {
        let doc = current(main)?.0;
        self.collect(false);
        self.bake_next(&doc).map(|_| ())
    }

    /// Stößt den nächsten offenen Effekt an. `Some(false)`: er lässt sich im Hintergrund nicht rechnen.
    fn bake_next(&mut self, doc: &Arc<Document>) -> Result<Option<bool>, String> {
        let Some(id) = self.unbaked(doc).into_iter().find(|id| !self.is_baked(*id)) else { return Ok(None) };
        if self.failed == Some(id.0) {
            return Ok(Some(false));
        }
        // Eine andere Effektebene ist inzwischen egal.
        if let Some(b) = self.baking.take_if(|b| b.layer != id.0) {
            b.cancel.store(true, Ordering::Relaxed);
        }
        if self.baking.is_none() {
            self.baked = None;
            let (tx, rx) = sync_channel(1);
            let cancel = Arc::new(AtomicBool::new(false));
            let (d, steps, stop) = (doc.clone(), self.pending[&id.0].clone(), cancel.clone());
            std::thread::Builder::new()
                .name("pc-bake".into())
                .stack_size(64 << 20)
                .spawn(move || { let _ = tx.send(bake(&d, id, &steps, None, Some(&stop))); })
                .map_err(|e| e.to_string())?;
            self.baking = Some(Baking { layer: id.0, result: rx, cancel });
        }
        Ok(Some(true))
    }

    /// Der Ausschnitt `(x0, y0, x1, y1)` in voller Schärfe; `zoom` = Bildschirmpunkte je Bildpunkt.
    pub fn detail(&mut self, main: &Session, at: (i32, i32, i32, i32), zoom: f64) -> Result<DetailResult, String> {
        let doc = current(main)?.0;
        let rect = Rect::new(at.0, at.1, at.2, at.3).intersect(&doc.bounds());
        self.last = None;
        if !is_big(&doc) || rect.is_empty() || u64::from(rect.width()) * u64::from(rect.height()) > DETAIL || zoom <= self.proxy(main)?.scale * 1.1 {
            return Ok(DetailResult::NotNeeded);
        }
        self.collect(false);
        match self.bake_next(&doc)? {
            Some(true) => return Ok(DetailResult::Working),
            Some(false) => return Ok(DetailResult::NotNeeded),
            None => {}
        }
        self.last = Some((rect, zoom));
        Ok(DetailResult::Ready(self.sharp(&doc, rect, zoom)?))
    }

    fn is_baked(&self, id: LayerId) -> bool {
        self.baked.as_ref().is_some_and(|(l, _)| *l == id.0)
    }

    /// Rechnet den Ausschnitt so fein, wie der Bildschirm ihn zeigen kann.
    fn sharp(&mut self, doc: &Arc<Document>, rect: Rect, zoom: f64) -> Result<Detail, String> {
        let full = if self.has_unbaked(doc) { Arc::new(self.finished(doc)?) } else { doc.clone() };
        let n = (1.0 / zoom).floor().max(1.0) as u32;
        let (rect, image) = render_small(&full, rect, n)?;
        Ok(Detail { rect, image })
    }
}
