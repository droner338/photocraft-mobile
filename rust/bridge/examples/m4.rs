//! PC-Test für M4: Bild-, Korrektur-, Mal- und Textbefehle; Teil-Neuzeichnen muss pixelgleich sein.
//! Aufruf: cargo run --release --example m4 -- <psd> <ausgabe.png>

use photocraft_android::engine::{self, Image, Redraw};
use serde_json::Value;

fn apply(shown: &mut Image, r: Redraw) -> String {
    match r {
        Redraw::Nothing => "nichts".into(),
        Redraw::Full(img) => {
            *shown = img;
            "ganz".into()
        }
        Redraw::Region(p) => {
            let w = p.image.width as usize * 4;
            for row in 0..p.image.height as usize {
                let dst = (p.y as usize + row) * shown.width as usize * 4 + p.x as usize * 4;
                shown.rgba[dst..dst + w].copy_from_slice(&p.image.rgba[row * w..row * w + w]);
            }
            format!("{}×{}", p.image.width, p.image.height)
        }
    }
}

fn state(s: &photocraft_engine::Session) -> Value {
    serde_json::from_str(&engine::state_json(s, 0)).unwrap()
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let bytes = std::fs::read(&args[1]).unwrap();
    let mut s = photocraft_engine::Session::new();
    let mut shown = engine::open_and_render(&mut s, "t.psd", &bytes).unwrap();
    let st = state(&s);
    println!("Auflösung {} dpi", st["resolution"]);
    let id_of = |st: &Value, n: &str| st["layers"].as_array().unwrap().iter().find(|l| l["name"] == n).map(|l| l["id"].as_u64().unwrap());
    let kreis = id_of(&st, "Kreis").unwrap();
    let steps: Vec<(&str, String)> = vec![
        ("image.imageRotation.90cw", "{}".into()),
        ("image.imageRotation.90ccw", "{}".into()),
        ("image.imageRotation.flipCanvasHorizontal", "{}".into()),
        ("image.rotation.arbitrary", r#"{"angle":5}"#.into()),
        ("edit.undo", "".into()),
        ("image.crop", r#"{"x":100,"y":50,"width":1000,"height":700}"#.into()),
        ("image.imageSize", r#"{"width":800,"height":560}"#.into()),
        ("layer.select", format!(r#"{{"layer":{kreis}}}"#)),
        ("paint.stroke", r##"{"points":[[100,100,0.2],[300,200,1],[500,150,0.5]],"size":40,"color":"#ff0000"}"##.into()),
        ("paint.stroke", r#"{"points":[[100,300,1],[500,300,1]],"size":30,"erase":true}"#.into()),
        ("layer.layerMask.revealAll", "{}".into()),
        ("paint.stroke", r##"{"points":[[200,100,1],[200,500,1]],"size":60,"color":"#000000","target":"mask"}"##.into()),
        ("layer.newAdjustmentLayer.brightnessContrast", r#"{"brightness":40,"contrast":20,"name":"Helligkeit/Kontrast"}"#.into()),
        ("layer.setAdjustment", r#"{"brightness":-30,"contrast":10}"#.into()),
        ("layer.newAdjustmentLayer.hueSaturation", r#"{"hue":30,"saturation":-20,"lightness":5}"#.into()),
        ("layer.newAdjustmentLayer.exposure", r#"{"exposure":0.5,"gamma":1.1}"#.into()),
        ("layer.newAdjustmentLayer.vibrance", r#"{"vibrance":30,"saturation":10}"#.into()),
        ("type.create", r##"{"x":60,"y":120,"text":"Hallo Welt","size":48,"color":"#ffffff"}"##.into()),
        ("type.edit", r#"{"text":"Hallo PhotoCraft"}"#.into()),
    ];
    let mut bad = 0;
    for (cmd, p) in &steps {
        let t = std::time::Instant::now();
        let r = engine::command(&mut s, cmd, p).unwrap_or_else(|e| panic!("{cmd}: {e}"));
        let kind = apply(&mut shown, r);
        let truth = engine::render_rgba(&s.active().unwrap().doc).unwrap();
        let ok = truth.width == shown.width && truth.rgba == shown.rgba;
        bad += usize::from(!ok);
        println!("{cmd:<44} {:>5} ms {kind:<10} {}×{} {}", t.elapsed().as_millis(), truth.width, truth.height, if ok { "OK" } else { "FALSCH" });
    }
    for l in state(&s)["layers"].as_array().unwrap() {
        println!("  {:<22} {:<11} Maske={} adjust={}", l["name"].as_str().unwrap(), l["kind"].as_str().unwrap(), l["hasMask"], l["adjust"]);
    }
    let info: Value = serde_json::from_str(&engine::query(&mut s, "type.info", "{}").unwrap()).unwrap();
    println!("type.info text = {}", info["text"]);
    let fonts = engine::query(&mut s, "type.fonts", "{}").unwrap();
    println!("Schriften: {}…", &fonts[..fonts.len().min(300)]);
    let img = &shown;
    let mut rgba = img.rgba.clone();
    for px in rgba.chunks_mut(4) {
        let a = px[3] as u32;
        if a > 0 && a < 255 { for c in 0..3 { px[c] = ((px[c] as u32 * 255 + a / 2) / a).min(255) as u8; } }
    }
    image::save_buffer(&args[2], &rgba, img.width, img.height, image::ColorType::Rgba8).unwrap();
    assert_eq!(bad, 0);
}
