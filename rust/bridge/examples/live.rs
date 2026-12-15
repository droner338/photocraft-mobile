//! PC-Test: Live-Vorschau, Blur-Arten, Text-Effekte, ein Rückgängig-Schritt pro Übernahme.
use photocraft_android::{engine, stage::Stage};
use serde_json::{Value, json};
use std::time::Instant;

fn state(s: &photocraft_engine::Session) -> Value {
    serde_json::from_str(&engine::state_json(s, 0)).unwrap()
}
fn save(name: &str, img: &engine::Image) {
    image::save_buffer(name, &img.rgba, img.width, img.height, image::ExtendedColorType::Rgba8).unwrap();
}

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let out = &a[2];
    let mut s = photocraft_engine::Session::new();
    let name = if a[1].ends_with(".psd") { "t.psd" } else { "t.png" };
    let orig = engine::open_and_render(&mut s, name, &std::fs::read(&a[1]).unwrap()).unwrap();
    println!("{}x{}", orig.width, orig.height);
    let st = state(&s);
    let layers = st["layers"].as_array().unwrap();
    for l in layers { println!("  {} {} {}", l["id"], l["kind"], l["name"]); }
    let photo = layers.iter().rev().find(|l| l["kind"] == "Pixel" || l["kind"] == "Raster").unwrap()["id"].clone();

    // a) Fehler nachstellen
    engine::command(&mut s, "layer.newAdjustmentLayer.vibrance", "{}").unwrap();
    println!("Blur bei aktiver Korrekturebene: {:?}", engine::command(&mut s, "filter.blur.gaussianBlur", r#"{"radius":3}"#).err());

    let mut stage = Stage::default();
    let sel = json!({"id":"layer.select","params":{"layer":photo}});
    let w = orig.width as f64;
    let kinds: Vec<(&str, Vec<Value>)> = vec![
        ("weich", vec![json!({"id":"filter.blur.gaussianBlur","params":{"radius":w*0.01},"px":["radius"]})]),
        ("bokeh", vec![json!({"id":"filter.blur.lensBlur","params":{"radius":(w*0.01).min(100.0)},"px":["radius"]})]),
        ("iris", vec![json!({"id":"filter.blurGallery.irisBlur","params":{"blur":w*0.02},"px":["blur"]})]),
        ("tilt", vec![json!({"id":"filter.blurGallery.tiltShift","params":{"blur":w*0.02},"px":["blur"]})]),
        ("bewegung", vec![json!({"id":"filter.blur.motionBlur","params":{"distance":w*0.04,"angle":0},"px":["distance"]})]),
        ("zoom", vec![json!({"id":"filter.blur.radialBlur","params":{"amount":20,"method":"zoom"}})]),
        ("dreh", vec![json!({"id":"filter.blur.radialBlur","params":{"amount":10,"method":"spin"}})]),
        ("drehd", vec![json!({"id":"filter.blur.radialBlur","params":{"amount":10,"method":"spin","quality":"draft"}})]),
        ("zoomd", vec![json!({"id":"filter.blur.radialBlur","params":{"amount":20,"method":"zoom","quality":"draft"}})]),
        ("bokeh100", vec![json!({"id":"filter.blur.lensBlur","params":{"radius":100,"brightness":40,"threshold":200},"px":["radius"]})]),
        ("korn", vec![json!({"id":"filter.noise.addNoise","params":{"amount":12,"monochromatic":true}})]),
        ("traum", vec![json!({"id":"filter.blur.gaussianBlur","params":{"radius":w*0.015},"px":["radius"]}), json!({"id":"edit.fade","params":{"mode":"screen","opacity":60}})]),
    ];
    for (n, steps) in &kinds {
        let mut all = vec![sel.clone()];
        all.extend(steps.clone());
        let js = Value::from(all).to_string();
        let t = Instant::now();
        let p = stage.preview(&s, &js);
        let t1 = t.elapsed().as_millis();
        let t = Instant::now();
        let p2 = stage.preview(&s, &js);
        let t2 = t.elapsed().as_millis();
        let _ = p2;
        match p { Ok(i) => save(&format!("{out}/{n}-v.png"), &i), Err(e) => println!("{n} Vorschau: {e}") }
        let before = s.active().unwrap().doc.clone();
        let t = Instant::now();
        let r = stage.apply(&mut s, &js).map(|f| f.image);
        let t3 = t.elapsed().as_millis();
        match r { Ok(i) => save(&format!("{out}/{n}-e.png"), &i), Err(e) => println!("{n} echt: {e}") }
        engine::command(&mut s, "edit.undo", "{}").unwrap();
        println!("{n}: Vorschau {t1}/{t2} ms, echt {t3} ms, 1x Rückgängig = vorher: {}", std::sync::Arc::ptr_eq(&before, &s.active().unwrap().doc));
    }

    // b) Korrektur: neue Ebene + Wert in einem Schritt
    let js = json!([{"id":"layer.newAdjustmentLayer.blackWhite","params":{"name":"SW"}}]).to_string();
    let t = Instant::now();
    stage.preview(&s, &js).unwrap();
    println!("SW Vorschau {} ms", t.elapsed().as_millis());
    let js = json!([{"id":"layer.newAdjustmentLayer.brightnessContrast","params":{"name":"H"}},{"id":"layer.setAdjustment","params":{"brightness":80}}]).to_string();
    save(&format!("{out}/hell-v.png"), &stage.preview(&s, &js).unwrap());
    let before = s.active().unwrap().doc.clone();
    let t = Instant::now();
    stage.apply(&mut s, &js).map(|f| f.image).unwrap();
    println!("Helligkeit echt {} ms", t.elapsed().as_millis());
    println!("adjust: {}", state(&s)["layers"].as_array().unwrap().iter().find(|l| l["active"] == true).unwrap()["adjust"]);
    engine::command(&mut s, "edit.undo", "{}").unwrap();
    println!("ein Schritt: {}", std::sync::Arc::ptr_eq(&before, &s.active().unwrap().doc));

    // c) Text mit Effekten
    let px = w * 0.12;
    engine::command(&mut s, "type.create", &json!({"x":w*0.1,"y":w*0.4,"text":"Hallo","size":px*72.0/st["resolution"].as_f64().unwrap(),"color":"#ffffff"}).to_string()).unwrap();
    let id = state(&s)["layers"].as_array().unwrap().iter().find(|l| l["active"] == true).unwrap()["id"].clone();
    let steps = json!([
        {"id":"layer.layerStyle.stroke","params":{"layer":id,"size":px*0.05,"color":"#d9508a","position":"outside","opacity":100},"px":["size"]},
        {"id":"layer.layerStyle.dropShadow","params":{"layer":id,"size":px*0.08,"distance":px*0.15,"angle":135,"useGlobalLight":false,"color":"#000000","opacity":70},"px":["size","distance"]},
        {"id":"layer.layerStyle.outerGlow","params":{"layer":id,"size":px*0.3,"spread":20,"color":"#ffee00","opacity":90},"px":["size"]}
    ]).to_string();
    let t = Instant::now();
    save(&format!("{out}/text-v.png"), &stage.preview(&s, &steps).unwrap());
    let t1 = t.elapsed().as_millis();
    let t = Instant::now();
    stage.preview(&s, &steps).unwrap();
    let t2 = t.elapsed().as_millis();
    let before = s.active().unwrap().doc.clone();
    let t = Instant::now();
    save(&format!("{out}/text-e.png"), &stage.apply(&mut s, &steps).map(|f| f.image).unwrap());
    println!("Text-Effekte: Vorschau {t1}/{t2} ms, echt+png {} ms", t.elapsed().as_millis());
    engine::command(&mut s, "edit.undo", "{}").unwrap();
    println!("ein Schritt: {}", std::sync::Arc::ptr_eq(&before, &s.active().unwrap().doc));
    stage.apply(&mut s, &steps).map(|f| f.image).unwrap();
    let edit = json!([{"id":"type.edit","params":{"layer":id,"text":"Hallo","runs":[{"start":0,"end":5,"size":px*72.0/st["resolution"].as_f64().unwrap()*1.5,"color":"#00ff00"}]}}]).to_string();
    save(&format!("{out}/size-v.png"), &stage.preview(&s, &edit).unwrap());
    save(&format!("{out}/size-e.png"), &stage.apply(&mut s, &edit).map(|f| f.image).unwrap());
    let l = state(&s)["layers"].as_array().unwrap().iter().find(|l| l["id"] == id).unwrap().clone();
    println!("Ebene: {l}");
    stage.apply(&mut s, &json!([{"id":"layer.layerStyle.stroke","params":{"layer":id,"enabled":false}}]).to_string()).map(|f| f.image).unwrap();
    println!("ohne Rand: {}", state(&s)["layers"].as_array().unwrap().iter().find(|l| l["id"] == id).unwrap()["fx"]);
    save(&format!("{out}/rand-aus.png"), &engine::render_rgba(&s.active().unwrap().doc).unwrap().reduced(1000));
}
