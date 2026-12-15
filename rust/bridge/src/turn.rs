//! Schnelles Drehen und Spiegeln großer Bilder.
//!
//! Die Engine setzt dabei jeden Bildpunkt einzeln um (bei 150 Megapixeln am PC 7 s je Ebene). Hier macht sie das nur
//! für alles außer den Pixel-Ebenen (Texte, Masken, Verläufe …); deren Bildpunkte werden kachelweise auf allen Kernen kopiert.

use std::collections::HashMap;

use photocraft_doc::{Document, Layer, LayerContent, LayerId, Rect, Surface};
use photocraft_engine::Session;
use rayon::prelude::*;
use serde_json::json;

use crate::live::{execute, fresh};

/// Woher ein Bildpunkt des gedrehten Bildes kommt; `w`, `h` = Größe vorher.
type From = fn(x: i32, y: i32, w: i32, h: i32) -> (i32, i32);

fn source(id: &str) -> Option<From> {
    Some(match id {
        "image.imageRotation.90cw" => |x, y, _, h| (y, h - 1 - x),
        "image.imageRotation.90ccw" => |x, y, w, _| (w - 1 - y, x),
        "image.imageRotation.180" => |x, y, w, h| (w - 1 - x, h - 1 - y),
        "image.imageRotation.flipCanvasHorizontal" => |x, y, w, _| (w - 1 - x, y),
        "image.imageRotation.flipCanvasVertical" => |x, y, _, h| (x, h - 1 - y),
        _ => return None,
    })
}

/// Das Rechteck, aus dem `r` kommt.
fn source_rect(r: Rect, from: From, w: i32, h: i32) -> Rect {
    let (a, b) = (from(r.x0, r.y0, w, h), from(r.x1 - 1, r.y1 - 1, w, h));
    Rect::new(a.0.min(b.0), a.1.min(b.1), a.0.max(b.0) + 1, a.1.max(b.1) + 1)
}

fn turned(s: &Surface, from: From, size: (i32, i32), new_size: (i32, i32), back: From) -> Surface {
    let (w, h) = size;
    let mut out = Surface::with_default(s.format(), &s.default_pixel());
    if s.tile_count() == 0 {
        return out;
    }
    let bpp = s.format().bytes_per_pixel();
    let area = source_rect(s.tile_bounds(), back, new_size.0, new_size.1);
    let tiles: Vec<_> = area
        .tiles()
        .collect::<Vec<_>>()
        .into_par_iter()
        .filter(|c| s.has_tiles_in(source_rect(c.rect(), from, w, h)))
        .map(|c| {
            let r = c.rect();
            let sr = source_rect(r, from, w, h);
            let src = s.to_interleaved(sr);
            let stride = sr.width() as usize * bpp;
            let at = |x, y| {
                let (sx, sy) = from(x, y, w, h);
                (sy - sr.y0) as isize * stride as isize + (sx - sr.x0) as isize * bpp as isize
            };
            // Innerhalb einer Zeile liegen die Quellpunkte immer gleich weit auseinander.
            let step = at(r.x0 + 1, r.y0) - at(r.x0, r.y0);
            let mut bytes = vec![0u8; r.width() as usize * r.height() as usize * bpp];
            for (y, row) in (r.y0..r.y1).zip(bytes.chunks_exact_mut(r.width() as usize * bpp)) {
                let mut p = at(r.x0, y);
                for px in row.chunks_exact_mut(bpp) {
                    px.copy_from_slice(&src[p as usize..p as usize + bpp]);
                    p += step;
                }
            }
            Surface::from_interleaved(s.format(), r, &bytes).take_tiles(r)
        })
        .flatten_iter()
        .collect();
    out.put_tiles(tiles);
    out
}

fn each(layers: &mut [Layer], f: &mut impl FnMut(LayerId, &mut Surface)) {
    for l in layers {
        if let LayerContent::Raster(s) = &mut l.content {
            f(l.id, s);
        }
        if let Some(c) = l.children_mut() {
            each(c, f);
        }
    }
}

/// Führt `id` aus, falls es ein Dreh- oder Spiegelbefehl ist. `false`: ist es nicht.
pub fn turn(main: &mut Session, id: &str) -> Result<bool, String> {
    let Some(from) = source(id) else { return Ok(false) };
    // Drehen um 90° wird vom Drehen in die andere Richtung umgekehrt, alles andere von sich selbst.
    let back = match id {
        "image.imageRotation.90cw" => source("image.imageRotation.90ccw"),
        "image.imageRotation.90ccw" => source("image.imageRotation.90cw"),
        _ => Some(from),
    }
    .unwrap_or(from);
    let doc = main.active().ok_or("Kein Dokument geöffnet")?.doc.clone();
    let mut light = Document::clone(&doc);
    let mut pixels: HashMap<LayerId, Surface> = HashMap::new();
    each(&mut light.layers, &mut |id, s| {
        let empty = Surface::with_default(s.format(), &s.default_pixel());
        pixels.insert(id, std::mem::replace(s, empty));
    });
    let mut s = fresh(light);
    execute(&mut s, id, json!({}))?;
    let mut new = Document::clone(&s.active().ok_or("Drehen ist fehlgeschlagen")?.doc);
    new.id = doc.id;
    let (size, new_size) = ((doc.size.width as i32, doc.size.height as i32), (new.size.width as i32, new.size.height as i32));
    each(&mut new.layers, &mut |id, s| {
        if let Some(old) = pixels.remove(&id) {
            *s = turned(&old, from, size, new_size, back);
        }
    });
    if !pixels.is_empty() {
        return Err("Drehen ist fehlgeschlagen".into());
    }
    main.edit("Rotate Canvas", |d: &mut Document, _| {
        *d = new;
        Ok(())
    })
    .map_err(|e| e.to_string())?;
    Ok(true)
}
