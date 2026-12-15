//! PC-Test: Looks als Übersicht, Effektebene über dem versteckten Foto, Dauer bei großen Bildern.
use photocraft_android::{engine, looks::LOOKS, stage::Stage};
use serde_json::{Value, json};
use std::time::Instant;

fn state(s: &photocraft_engine::Session) -> Value {
    serde_json::from_str(&engine::state_json(s, 0)).unwrap()
}

fn main() {
    let a: Vec<String> = std::env::args().collect(); // <bild> <ausgabeordner>
    let out = &a[2];
    let ext = a[1].rsplit('.').next().unwrap();
    let mut s = photocraft_engine::Session::new();
    let orig = engine::open_and_render(&mut s, &format!("t.{ext}"), &std::fs::read(&a[1]).unwrap()).unwrap();
    let photo = state(&s)["layers"][0]["id"].clone();
    let side = f64::from(orig.width.max(orig.height));
    let save = |n: &str, i: &engine::Image| image::save_buffer(format!("{out}/{n}.png"), &i.rgba, i.width, i.height, image::ExtendedColorType::Rgba8).unwrap();
    save("00-original", &orig.reduced(600));
    // Überblenden über eine Hilfsebene, die danach wieder verschmilzt.
    let mix = |r: f64, mode: &str, v: f64| vec![
        json!({"id":"layer.duplicate","params":{}}),
        json!({"id":"filter.blur.gaussianBlur","params":{"radius":side*r},"px":["radius"]}),
        json!({"id":"layer.setProps","params":{"blend":mode,"opacity":v/100.0}}),
        json!({"id":"layer.mergeDown","params":{}}),
    ];
    let soft = |v: f64| mix(0.007, "normal", v);
    let glow = |v: f64| mix(0.02, "screen", v);
    let vignette = vec![
        json!({"id":"layer.newFillLayer.gradient","params":{"style":"radial","scale":100.0*f64::from(orig.width).hypot(f64::from(orig.height))/side,"angle":if orig.width > orig.height {0} else {90},"stops":[[0,"#ffffff"],[0.35,"#ffffff"],[1,"#000000"]]}}),
        json!({"id":"layer.setProps","params":{"blend":"multiply","opacity":0.6,"clipped":true}}),
        json!({"id":"layer.mergeDown","params":{}}),
    ];
    // So baut die App die Effektebene: Foto kopieren, Filter auf die Kopie, Foto verstecken.
    let fx = |f: Vec<Value>| {
        let mut v = vec![
            json!({"id":"layer.select","params":{"layer":photo}}),
            json!({"id":"layer.setProps","params":{"layer":photo,"visible":true}}),
            json!({"id":"layer.duplicate","params":{"layer":photo}}),
        ];
        v.extend(f);
        v.push(json!({"id":"layer.setProps","params":{"name":"Effekte [{\"kind\":\"Blur\"}]"}}));
        v.push(json!({"id":"layer.setProps","params":{"layer":photo,"visible":false}}));
        v
    };
    let mut stage = Stage::default();
    for (i, l) in LOOKS.iter().enumerate() {
        let js = json!([{"id":"layer.select","params":{"layer":photo}},{"id":"app.look","params":{"look":l.id,"name":format!("Look: {}", l.id)}}]).to_string();
        let t = Instant::now();
        stage.thumb(&s, &js, 200).unwrap();
        let t1 = t.elapsed();
        let t = Instant::now();
        let img = stage.preview(&s, &js).unwrap();
        println!("{} Kachel {t1:?} Vorschau {:?}", l.id, t.elapsed());
        save(&format!("{:02}-{}", i + 1, l.id), &img.reduced(600));
    }
    for (n, f) in [("soft", soft(75.0)), ("glow", glow(40.0)), ("vignette", vignette.clone())] {
        let img = stage.preview(&s, &Value::from(fx(f)).to_string()).unwrap();
        save(&format!("fx-{n}"), &img.reduced(600));
    }
    let mut all = soft(60.0);
    all.extend(glow(20.0));
    all.extend(vignette);
    all.push(json!({"id":"filter.noise.addNoise","params":{"amount":8,"monochromatic":true}}));
    let mut steps = fx(all);
    steps.push(json!({"id":"app.look","params":{"look":"eisblau","name":"Look: Eisblau"}}));
    let before = s.active().unwrap().doc.clone();
    let t = Instant::now();
    let img = stage.apply(&mut s, &Value::from(steps).to_string()).map(|f| f.image).unwrap();
    println!("Alles übernehmen: {:?}", t.elapsed());
    save("99-alles", &img.reduced(600));
    for l in state(&s)["layers"].as_array().unwrap() {
        println!("  {} {} {} sichtbar={} {}", l["id"], l["kind"], l["name"], l["visible"], l["adjust"]);
    }
    println!("Schritte: {}", state(&s)["past"]);
    // Wert ändern wie in der App: alte Effektebene weg, neu aus dem unveränderten Foto.
    let layers = |s: &photocraft_engine::Session| state(s)["layers"].as_array().unwrap().clone();
    let old = layers(&s)[1]["id"].clone();
    let mut again = vec![json!({"id":"layer.delete","params":{"layer":old}})];
    again.extend(fx(glow(30.0)));
    again.push(json!({"id":"layer.select","params":{"layer":photo}}));
    stage.preview(&s, &Value::from(again.clone()).to_string()).unwrap();
    stage.apply(&mut s, &Value::from(again).to_string()).map(|f| f.image).unwrap();
    let names = |s: &photocraft_engine::Session| layers(s).iter().map(|l| format!("{} {}", l["name"], l["visible"])).collect::<Vec<_>>();
    println!("Nach Änderung: {:?}", names(&s));
    assert_eq!(layers(&s).len(), 3);
    assert!(layers(&s)[0]["name"].as_str().unwrap().starts_with("Look"), "der Look bleibt oben");
    assert!(layers(&s)[1]["name"].as_str().unwrap().starts_with("Effekte "));
    // Drehen und Zuschneiden erfassen auch das versteckte Foto: ohne Effekte muss es genau gleich liegen.
    let (w, h) = (orig.width, orig.height);
    engine::command(&mut s, "image.imageRotation.90cw", "{}").unwrap();
    engine::command(&mut s, "image.crop", &json!({"x":h/4,"y":w/4,"width":h/2,"height":w/2}).to_string()).unwrap();
    let bare = json!([
        {"id":"layer.delete","params":{"layer":layers(&s)[0]["id"]}},
        {"id":"layer.delete","params":{"layer":layers(&s)[1]["id"]}},
        {"id":"layer.setProps","params":{"layer":photo,"visible":true}}
    ]);
    let bare = stage.apply(&mut s, &bare.to_string()).map(|f| f.image).unwrap();
    engine::command(&mut s, "edit.undo", "{}").unwrap();
    let mut plain = photocraft_engine::Session::new();
    engine::open_and_render(&mut plain, &format!("t.{ext}"), &std::fs::read(&a[1]).unwrap()).unwrap();
    engine::command(&mut plain, "image.imageRotation.90cw", "{}").unwrap();
    engine::command(&mut plain, "image.crop", &json!({"x":h/4,"y":w/4,"width":h/2,"height":w/2}).to_string()).unwrap();
    let plain = engine::render_rgba(&plain.active().unwrap().doc).unwrap();
    assert_eq!((bare.width, bare.height), (plain.width, plain.height));
    assert!(bare.rgba == plain.rgba, "Foto ohne Effekte ist nach Drehen und Zuschneiden unverändert");
    println!("Original unter den Effekten bitgleich: {}x{}", bare.width, bare.height);
    // Rezept und verstecktes Foto überstehen PSD.
    let psd = format!("{out}/fx.psd");
    engine::query(&mut s, "file.saveACopy", &json!({"path":psd}).to_string()).unwrap();
    let mut r = photocraft_engine::Session::new();
    let img = engine::open_and_render(&mut r, "fx.psd", &std::fs::read(&psd).unwrap()).unwrap();
    save("98-psd", &img.reduced(600));
    assert_eq!(names(&s), names(&r));
    for _ in 0..3 { engine::command(&mut s, "edit.undo", "{}").unwrap(); }
    engine::command(&mut s, "edit.undo", "{}").unwrap();
    assert!(std::sync::Arc::ptr_eq(&before, &s.active().unwrap().doc) || state(&s)["layers"].as_array().unwrap().len() == 1);
    // Knapper Speicher: ohne weniger Kerne lehnt die Engine den Weichzeichner ab.
    let mut tight = photocraft_engine::Session::new();
    engine::open_and_render(&mut tight, &format!("t.{ext}"), &std::fs::read(&a[1]).unwrap()).unwrap();
    for mb in [1600u32, 1500, 1400, 1300, 1200, 1100, 1000] {
        tight.edit_prefs(|p| { p.performance.memory_usage_mb = mb; p.performance.memory_usage_percent = None; });
        let blur = json!({"radius": side * 0.02});
        let direct = engine::command(&mut tight, "filter.blur.gaussianBlur", &blur.to_string()).err();
        if direct.is_none() { engine::command(&mut tight, "edit.undo", "{}").unwrap(); }
        let t = Instant::now();
        let r = stage.apply(&mut tight, &json!([{"id":"filter.blur.gaussianBlur","params":blur}]).to_string()).map(|f| f.image);
        println!("{mb} MB: direkt {:?}, mit Wiederholung {:?} {:?}", direct.map(|e| e.chars().take(40).collect::<String>()), r.as_ref().map(|_| "ok"), t.elapsed());
        if r.is_ok() { engine::command(&mut tight, "edit.undo", "{}").unwrap(); }
    }
    println!("Alles bestanden");
}
