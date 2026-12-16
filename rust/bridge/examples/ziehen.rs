//! PC-Test: angehobene Textebene (Ziehen auf der GPU) gegen das echte Ergebnis der Engine, und der Export mit neuem Datum.
use photocraft_android::{engine, stage::{Detail, Lift, Shown, Stage}};
use photocraft_doc::LayerId;
use serde_json::{Value, json};
use std::time::Instant;

type Session = photocraft_engine::Session;

fn text(s: &Session) -> Value {
    serde_json::from_str::<Value>(&engine::state_json(s, 0)).unwrap()["layers"].as_array().unwrap().iter().find(|l| l["kind"] == "Type").unwrap().clone()
}

/// Legt `d` über das Bild, verschoben um (dx, dy) Bildpunkte, wie es der Renderer tut.
fn blend(to: &mut engine::Image, full: f64, d: &Detail, dx: i32, dy: i32) {
    let px = f64::from(d.rect.width()) / f64::from(d.image.width); // Bildpunkte je Punkt im Ausschnitt
    for y in 0..to.height {
        for x in 0..to.width {
            let (u, v) = (((f64::from(x) + 0.5) * full - f64::from(d.rect.x0 + dx)) / px, ((f64::from(y) + 0.5) * full - f64::from(d.rect.y0 + dy)) / px);
            if u < 0.0 || v < 0.0 || u >= f64::from(d.image.width) || v >= f64::from(d.image.height) {
                continue;
            }
            let s = (v as usize * d.image.width as usize + u as usize) * 4;
            let t = (y as usize * to.width as usize + x as usize) * 4;
            let a = 255 - u32::from(d.image.rgba[s + 3]);
            for c in 0..4 {
                to.rgba[t + c] = (u32::from(d.image.rgba[s + c]) + (u32::from(to.rgba[t + c]) * a + 127) / 255).min(255) as u8;
            }
        }
    }
}

fn main() {
    let a: Vec<String> = std::env::args().collect(); // <bild.jpg> <ausgabeordner>
    let out = &a[2];
    let save = |n: &str, i: &engine::Image| image::save_buffer(format!("{out}/{n}.png"), &i.rgba, i.width, i.height, image::ExtendedColorType::Rgba8).unwrap();
    for above in [false, true] {
        let mut s = Session::new();
        s.edit_prefs(|p| { p.performance.memory_usage_mb = 2500; p.performance.memory_usage_percent = None; });
        let mut stage = Stage::default();
        let f = stage.open(&mut s, "t.jpg", &std::fs::read(&a[1]).unwrap()).unwrap();
        let (w, h) = (f64::from(f.full.0), f64::from(f.full.1));
        let dpi = serde_json::from_str::<Value>(&engine::state_json(&s, 0)).unwrap()["resolution"].as_f64().unwrap();
        stage.command(&mut s, "type.create", &json!({"x":w*0.5,"y":h*0.4,"text":"Sommer 26","align":"center","size":h*0.1*72.0/dpi,"color":"#ffcc33"}).to_string()).unwrap();
        let id = text(&s)["id"].as_u64().unwrap();
        let fx = json!([
            {"id":"layer.layerStyle.dropShadow","params":{"layer":id,"color":"#000000","angle":120,"distance":w*0.01,"useGlobalLight":false,"size":w*0.01,"opacity":80},"px":["size","distance"]},
            {"id":"layer.layerStyle.stroke","params":{"layer":id,"color":"#ffffff","size":w*0.003},"px":["size"]},
            {"id":"layer.setProps","params":{"layer":id,"opacity":0.8}}
        ]);
        stage.apply(&mut s, &fx.to_string()).unwrap();
        if above {
            stage.command(&mut s, "layer.newAdjustmentLayer.vibrance", "{}").unwrap();
            stage.command(&mut s, "layer.setAdjustment", r#"{"vibrance":60,"temperature":30}"#).unwrap();
            stage.command(&mut s, "layer.select", &json!({"layer":id}).to_string()).unwrap();
        }
        let before = stage.rebuilt(&s).unwrap();
        let full = w / f64::from(before.image.width);
        for zoom in [1080.0 / w, 1.0] {
            let t = Instant::now();
            let l: Lift = stage.lift(&s, LayerId(id), zoom).unwrap().expect("nicht angehoben");
            let ms = t.elapsed().as_millis();
            let mut img = engine::Image { width: before.image.width, height: before.image.height, rgba: before.image.rgba.clone() };
            blend(&mut img, full, l.under.as_ref().unwrap(), 0, 0);
            let (dx, dy) = ((w * 0.1) as i32, (h * 0.2) as i32);
            blend(&mut img, full, &l.sprite, dx, dy);
            // Das echte Ergebnis, danach wieder zurück.
            let t = Instant::now();
            let x: [f64; 4] = serde_json::from_value(text(&s)["box"].clone()).unwrap();
            let turned = |deg: f64, k: f64| { let (b, a) = deg.to_radians().sin_cos(); let (a, b) = (a * k, b * k); json!([a, b, -b, a, x[0] + f64::from(dx) - a * x[0] + b * x[1], x[1] + f64::from(dy) - b * x[0] - a * x[1]]) };
            let shown = stage.command(&mut s, "edit.transform", &json!({"layer":id,"matrix":turned(0.0, 1.0)}).to_string()).unwrap();
            let engine_ms = t.elapsed().as_millis();
            let real = stage.rebuilt(&s).unwrap().image;
            if let Shown::Full(f) = shown {
                let d: u64 = f.image.rgba.iter().zip(&real.rgba).map(|(a, b)| u64::from(a.abs_diff(*b))).sum();
                println!("    Anzeige-Kopie nach dem Ziehen: Abweichung {:.3}", d as f64 / real.rgba.len() as f64);
                assert!((d as f64) < 0.3 * real.rgba.len() as f64);
            }
            let d: u64 = img.rgba.iter().zip(&real.rgba).map(|(a, b)| u64::from(a.abs_diff(*b))).sum();
            let mean = d as f64 / img.rgba.len() as f64;
            println!("Korrektur darüber {above}, Zoom {zoom:.2}: anheben {ms} ms ({}x{}), Engine {engine_ms} ms, Abweichung {mean:.3}", l.sprite.image.width, l.sprite.image.height);
            if zoom < 1.0 { save(&format!("zug-{above}-gpu"), &img.reduced(1400)); save(&format!("zug-{above}-engine"), &real.reduced(1400)); }
            stage.command(&mut s, "edit.undo", "{}").unwrap();
            // Drehen und vergrößern: die Mitte muss dort landen, wo der Finger sie hingezogen hat.
            stage.command(&mut s, "edit.transform", &json!({"layer":id,"matrix":turned(25.0, 0.7)}).to_string()).unwrap();
            let b: [f64; 4] = serde_json::from_value(text(&s)["box"].clone()).unwrap();
            let off = (b[0] - x[0] - f64::from(dx)).hypot(b[1] - x[1] - f64::from(dy));
            println!("    Nach Drehen: Mitte {off:.1} px daneben, Kasten {:.0}x{:.0} statt {:.0}x{:.0}, Winkel {}", b[2], b[3], x[2] * 0.7, x[3] * 0.7, text(&s)["angle"]);
            assert!(mean < 0.8 && off < w * 0.002 && (b[2] - x[2] * 0.7).abs() < w * 0.003);
            stage.command(&mut s, "edit.undo", "{}").unwrap();
        }
        for ext in ["png", "jpg"] {
            let t = Instant::now();
            let b = stage.export(&s, ext, Some(12.0), "2026:12:16 10:20:30", "+01:00").unwrap().unwrap();
            println!("Export {ext}: {} ms, {} KB", t.elapsed().as_millis(), b.len() >> 10);
            std::fs::write(format!("{out}/zug-{above}.{ext}"), b).unwrap();
            if above { engine::query(&mut s, "file.saveACopy", &json!({"path":format!("{out}/alt.{ext}"),"quality":12}).to_string()).unwrap(); }
        }
    }
}
