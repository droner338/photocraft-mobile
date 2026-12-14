//! PC-Test: Textebene schrittweise drehen/skalieren (wie Zwei-Finger-Geste).
use photocraft_android::engine;
use std::time::Instant;

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let mut s = photocraft_engine::Session::new();
    engine::open_and_render(&mut s, "t.psd", &std::fs::read(&a[1]).unwrap()).unwrap();
    engine::command(&mut s, "type.create", r##"{"x":200,"y":300,"text":"Dreh mich","size":60,"color":"#ffffff"}"##).unwrap();
    let id = serde_json::from_str::<serde_json::Value>(&engine::state_json(&s, 0)).unwrap()["layers"][0]["id"].clone();
    for i in 0..10 {
        let t = Instant::now();
        let r = engine::command(&mut s, "edit.transform", &format!(r#"{{"layer":{id},"rotate":4,"scaleX":103,"scaleY":103,"dx":3,"dy":0,"coalesce":"g1"}}"#));
        let kind = match &r { Ok(engine::Redraw::Region(p)) => format!("Bereich {}×{}", p.image.width, p.image.height), Ok(engine::Redraw::Full(_)) => "ganz".into(), Ok(_) => "nichts".into(), Err(e) => e.clone() };
        if i % 3 == 0 { println!("Schritt {i}: {kind} {} ms", t.elapsed().as_millis()) }
    }
    let st: serde_json::Value = serde_json::from_str(&engine::state_json(&s, 0)).unwrap();
    println!("Art: {}", st["layers"][0]["kind"]);
    println!("info: {}", engine::query(&mut s, "type.info", &format!(r#"{{"layer":{id}}}"#)).unwrap().chars().take(300).collect::<String>());
    let img = engine::render_rgba(&s.active().unwrap().doc).unwrap();
    image::save_buffer("tx.png", &img.rgba, img.width, img.height, image::ExtendedColorType::Rgba8).unwrap();
    engine::command(&mut s, "edit.undo", "").unwrap();
    let st: serde_json::Value = serde_json::from_str(&engine::state_json(&s, 0)).unwrap();
    println!("nach 1× Rückgängig: oberste Ebene {} ({})", st["layers"][0]["name"], st["layers"][0]["kind"]);
    println!("pick nach Undo bei Ausgangspos: {}", engine::query(&mut s, "layer.pickAt", r#"{"x":250,"y":280,"list":true,"select":false}"#).unwrap());
}
