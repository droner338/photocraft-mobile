//! PC-Test für sehr große Bilder: Dauer der Schritte, und ob Anzeige-Kopie, scharfer Ausschnitt und
//! aufgeschobene Effekte zum echten Bild passen.
use photocraft_android::{engine, stage::{DetailResult, Frame, Stage}};
use serde_json::{Value, json};
use std::time::Instant;

type Session = photocraft_engine::Session;

fn layers(s: &Session) -> Vec<Value> {
    serde_json::from_str::<Value>(&engine::state_json(s, 0)).unwrap()["layers"].as_array().unwrap().clone()
}

/// Mittlere und größte Abweichung.
fn diff(a: &engine::Image, b: &engine::Image) -> (f64, u8) {
    assert_eq!((a.width, a.height), (b.width, b.height));
    let (mut sum, mut max) = (0u64, 0);
    for (x, y) in a.rgba.iter().zip(&b.rgba) {
        let d = x.abs_diff(*y);
        sum += u64::from(d);
        max = max.max(d);
    }
    (sum as f64 / a.rgba.len() as f64, max)
}

#[allow(unused_assignments)]
fn main() {
    let a: Vec<String> = std::env::args().collect(); // <bild.jpg> <ausgabeordner> [MB]
    let out = &a[2];
    let mut s = Session::new();
    let mb: u32 = a.get(3).map_or(4096, |v| v.parse().unwrap());
    s.edit_prefs(|p| { p.performance.memory_usage_mb = mb; p.performance.memory_usage_percent = None; });
    let mut stage = Stage::default();
    let mut t = Instant::now();
    macro_rules! lap { ($n:expr) => { println!("{:<40} {:>6} ms", $n, t.elapsed().as_millis()); t = Instant::now(); } }
    let save = |n: &str, i: &engine::Image| image::save_buffer(format!("{out}/{n}.png"), &i.rgba, i.width, i.height, image::ExtendedColorType::Rgba8).unwrap();
    macro_rules! check { ($n:expr, $f:expr) => {{
        let f: Frame = $f;
        let (mean, max) = diff(&f.image, &stage.rebuilt(&s).unwrap().image);
        println!("    Kopie gegen neu gebaut: {:<28} Mittel {mean:.3}, größte {max}", $n);
        assert!(mean < 0.6, "{} weicht ab", $n);
        t = Instant::now();
    }}; }

    let f = stage.open(&mut s, "t.jpg", &std::fs::read(&a[1]).unwrap()).unwrap();
    lap!("Öffnen und zeigen");
    let (w, h) = f.full;
    println!("    {w}x{h}, Anzeige {}x{}", f.image.width, f.image.height);
    let photo = layers(&s)[0]["id"].clone();
    let side = f64::from(w.max(h));
    let look = |l: &str| vec![json!({"id":"layer.select","params":{"layer":photo}}), json!({"id":"app.look","params":{"look":l,"name":"Look: x\u{2063}7\u{2063}90"}}), json!({"id":"layer.select","params":{"layer":photo}})];
    let js = |v: Vec<Value>| Value::from(v).to_string();
    stage.thumb(&s, &js(look("klar")), 300).unwrap();
    lap!("Erste Kachel");
    stage.preview(&s, &js(look("klar"))).unwrap();
    lap!("Erste Vorschau");
    let f = stage.apply(&mut s, &js(look("klar"))).unwrap();
    lap!("Look übernehmen");
    check!("Look", f);
    let id = layers(&s)[0]["id"].clone();
    let f = stage.apply(&mut s, &json!([{"id":"layer.setProps","params":{"layer":id,"opacity":0.6}}]).to_string()).unwrap();
    lap!("Stärke übernehmen");
    check!("Stärke", f);

    // Effekte wie in der App.
    let fx = |r: f64, o: f64, bake: bool| {
        let mut v = vec![json!({"id":"layer.select","params":{"layer":photo}}), json!({"id":"layer.duplicate","params":{"layer":photo}})];
        v.extend([
            json!({"id":"layer.duplicate","params":{},"bake":bake}),
            json!({"id":"filter.blur.gaussianBlur","params":{"radius":side*r},"px":["radius"],"bake":bake}),
            json!({"id":"layer.setProps","params":{"blend":"screen","opacity":o},"bake":bake}),
            json!({"id":"layer.mergeDown","params":{},"bake":bake}),
        ]);
        v.extend([
            json!({"id":"layer.setProps","params":{"name":"Effekte [{\"kind\":\"Glow\"}]"}}),
            json!({"id":"layer.setProps","params":{"layer":photo,"visible":false}}),
            json!({"id":"layer.select","params":{"layer":photo}}),
        ]);
        v
    };
    let f = stage.apply(&mut s, &js(fx(0.01, 0.4, true))).unwrap();
    lap!("Glow übernehmen");
    check!("Glow", f);
    assert!(layers(&s)[1]["name"].as_str().unwrap().ends_with("}] "), "die Effektebene ist als offen markiert");
    let rect = (w as i32 / 3, h as i32 / 3, w as i32 / 3 + 1000, h as i32 / 3 + 1400);
    let mut rounds = 0;
    let sharp = loop {
        match stage.detail(&s, rect, 1.0).unwrap() {
            DetailResult::Ready(d) => break d,
            DetailResult::Working => { rounds += 1; std::thread::sleep(std::time::Duration::from_millis(20)); }
            DetailResult::NotNeeded => panic!("Ausschnitt fehlt"),
        }
    };
    lap!(format!("Scharfer Ausschnitt mit Effekt ({rounds}x gefragt)"));
    stage.detail(&s, rect, 1.0).unwrap();
    lap!("Scharfer Ausschnitt noch einmal");
    stage.detail(&s, (0, 0, w as i32, h as i32 / 5), 0.4).unwrap();
    lap!("Großer Ausschnitt");
    stage.detail(&s, rect, 1.0).unwrap();
    let mut plain = Session::new();
    engine::open(&mut plain, "t.jpg", &std::fs::read(&a[1]).unwrap()).unwrap();
    {
        // Dasselbe ohne Aufschub, Schritt für Schritt im vollen Bild.
        let p2 = layers(&plain)[0]["id"].clone();
        for mut st in look("klar").into_iter().take(1).chain(fx(0.01, 0.4, false)).chain(look("klar")) {
            if st["params"]["layer"] == photo { st["params"]["layer"] = p2.clone(); }
            let (id, mut p) = (st["id"].as_str().unwrap().to_string(), st["params"].take());
            if id == "app.look" {
                p = json!({"name":"Look: x","fileName":"klar.cube","data":photocraft_android::looks::find("klar").unwrap().cube()});
                let fxl = layers(&plain)[0]["id"].clone();
                plain.execute("layer.select", json!({"layer":fxl})).unwrap();
                plain.execute("layer.newAdjustmentLayer.colorLookup", p).unwrap();
                let l = layers(&plain)[0]["id"].clone();
                plain.execute("layer.setProps", json!({"layer":l,"opacity":0.6})).unwrap();
                continue;
            }
            plain.execute(&id, p).unwrap();
        }
    }
    t = Instant::now();
    let direct = engine::render_rect(&plain.active().unwrap().doc, sharp.rect).unwrap();
    let d = diff(&sharp.image, &direct);
    println!("    Aufgeschoben gegen direkt: {d:?}");
    assert_eq!(d.1, 0, "aufgeschobene Effekte sind bitgleich");
    save("gross-scharf", &sharp.image);

    let f = stage.command(&mut s, "edit.undo", "{}").map(full).unwrap();
    lap!("Rückgängig");
    check!("Rückgängig", f);
    let f = stage.command(&mut s, "edit.redo", "{}").map(full).unwrap();
    lap!("Wiederholen");
    check!("Wiederholen", f);

    // Text schreiben, oft ein kleines Stück ziehen, drehen.
    let top = layers(&s)[0]["id"].clone();
    let dpi = serde_json::from_str::<Value>(&engine::state_json(&s, 0)).unwrap()["resolution"].as_f64().unwrap();
    let f = stage.apply(&mut s, &json!([
        {"id":"layer.select","params":{"layer":top}},
        {"id":"type.create","params":{"x":w/4,"y":h/3,"text":"egomaid","size":side*0.05*72.0/dpi,"color":"#ffffff"}},
        {"id":"layer.layerStyle.stroke","params":{"size":side*0.002,"color":"#ff0000","position":"outside"},"px":["size","distance"]}
    ]).to_string()).unwrap();
    lap!("Text schreiben");
    save("gross-text", &f.image);
    check!("Text", f);
    let text = layers(&s)[0]["id"].clone();
    let mut f = None;
    for _ in 0..40 { f = Some(stage.command(&mut s, "edit.transform", &json!({"layer":text,"dx":13,"dy":7,"coalesce":"zug"}).to_string()).map(full).unwrap()); }
    lap!("Text 40-mal ziehen");
    check!("Ziehen", f.unwrap());
    let f = stage.command(&mut s, "edit.transform", &json!({"layer":text,"rotate":12,"scaleX":130,"scaleY":130}).to_string()).map(full).unwrap();
    lap!("Text drehen und vergrößern");
    check!("Drehen", f);

    // Malen auf eigener Ebene.
    let f = stage.apply(&mut s, &json!([
        {"id":"layer.new.layer","params":{"name":"Zeichnung"}},
        {"id":"paint.stroke","params":{"points":[[w/5,h/5,1.0],[w/2,h/4,0.7],[w/2,h/2,1.0]],"size":side/60.0,"opacity":100,"hardness":80,"color":"#00ff00"}}
    ]).to_string()).unwrap();
    lap!("Erster Strich");
    check!("Strich", f);
    let f = stage.command(&mut s, "paint.stroke", &json!({"points":[[w/5,h/2,1.0],[w/2,h/3,0.7]],"size":side/60.0,"opacity":100,"hardness":80,"color":"#0000ff"}).to_string()).map(full).unwrap();
    lap!("Zweiter Strich");
    save("gross-strich", &f.image);
    check!("Strich 2", f);

    // Zwischensicherung merkt sich den offenen Effekt, ein Export rechnet ihn fertig.
    let psd = format!("{out}/gross.pcraft");
    stage.query(&mut s, "file.saveACopy", &json!({"path":psd,"draft":true}).to_string()).unwrap();
    lap!("Zwischensichern");
    let mut again = Session::new();
    engine::open(&mut again, "gross.pcraft", &std::fs::read(&psd).unwrap()).unwrap();
    lap!("Wiederherstellen");
    println!("    {} MB", std::fs::metadata(&psd).unwrap().len() >> 20);
    let names: Vec<String> = layers(&again).iter().map(|l| l["name"].as_str().unwrap().to_string()).collect();
    println!("    {names:?}");
    assert!(names.iter().any(|n| n.starts_with("Effekte [") && n.ends_with(' ')));
    assert!(names.contains(&"Look: x\u{2063}7\u{2063}90".to_string()), "Hinweis auf die Vorlage bleibt");
    drop(again);
    t = Instant::now();
    for ext in ["png", "jpg"] {
        let p = format!("{out}/gross.{ext}");
        stage.query(&mut s, "file.saveACopy", &json!({"path":p}).to_string()).unwrap();
        lap!(format!("Speichern als {ext}"));
        println!("    {} MB", std::fs::metadata(&p).unwrap().len() >> 20);
    }

    let f = stage.command(&mut s, "image.imageRotation.90cw", "{}").map(full).unwrap();
    lap!("Drehen mit Effekt");
    check!("Gedreht", f);
    assert!(layers(&s).iter().all(|l| !l["name"].as_str().unwrap().ends_with(' ')), "Effekte sind jetzt fest gerechnet");
    // Alle Richtungen genau wie in der Engine.
    for dir in ["90cw", "90ccw", "180", "flipCanvasHorizontal", "flipCanvasVertical"] {
        let id = format!("image.imageRotation.{dir}");
        t = Instant::now();
        assert!(photocraft_android::turn::turn(&mut s, &id).unwrap());
        lap!(format!("Schnell: {dir}"));
        let fast = s.active().unwrap().doc.clone();
        s.execute("edit.undo", json!({})).unwrap();
        t = Instant::now();
        s.execute(&id, json!({})).unwrap();
        lap!(format!("Engine:  {dir}"));
        let slow = s.active().unwrap().doc.clone();
        s.execute("edit.undo", json!({})).unwrap();
        assert_eq!(fast.size, slow.size);
        let (a, b) = (engine::render_rgba(&fast).unwrap(), engine::render_rgba(&slow).unwrap());
        assert!(a.rgba == b.rgba, "{dir} ist bitgleich");
        let photo = |d: &photocraft_doc::Document| d.layers.first().unwrap().surface().unwrap().to_interleaved(d.bounds());
        assert!(photo(&fast) == photo(&slow), "{dir}: auch das versteckte Foto");
    }
    t = Instant::now();
    let f = stage.command(&mut s, "image.crop", &json!({"x":100,"y":100,"width":h/4,"height":w/4}).to_string()).map(full).unwrap();
    lap!("Zuschneiden");
    assert_eq!(f.full, (h / 4, w / 4));
    save("gross-zugeschnitten", &f.image.reduced(900));
    let f = stage.command(&mut s, "edit.undo", "{}").map(full).unwrap();
    assert_eq!(f.full, (h, w));
    println!("Alles bestanden");
}

fn full(s: photocraft_android::stage::Shown) -> Frame {
    match s {
        photocraft_android::stage::Shown::Full(f) => f,
        _ => panic!("Bild fehlt"),
    }
}
