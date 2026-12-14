//! PC-Test: Text unter dem Finger finden und mit coalesce verschieben (ein Rückgängig-Schritt).
use photocraft_android::engine;

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let mut s = photocraft_engine::Session::new();
    let original = engine::open_and_render(&mut s, "t.psd", &std::fs::read(&a[1]).unwrap()).unwrap();
    engine::command(&mut s, "type.create", r##"{"x":60,"y":120,"text":"Zieh mich","size":60,"color":"#ffffff"}"##).unwrap();
    for (x, y) in [(100, 100), (700, 600)] {
        println!("pickAt {x},{y}: {}", engine::query(&mut s, "layer.pickAt", &format!(r#"{{"x":{x},"y":{y},"list":true,"select":false}}"#)).unwrap());
    }
    let id = serde_json::from_str::<serde_json::Value>(&engine::state_json(&s, 0)).unwrap()["layers"].as_array().unwrap().iter().find(|l| l["kind"] == "Type").unwrap()["id"].clone();
    for _ in 0..5 {
        let r = engine::command(&mut s, "layer.translate", &format!(r#"{{"layer":{id},"dx":20,"dy":10,"coalesce":"drag-1"}}"#)).unwrap();
        if let engine::Redraw::Region(p) = r { println!("Bereich {}×{} bei {},{}", p.image.width, p.image.height, p.x, p.y) }
    }
    let r = engine::command(&mut s, "edit.undo", "").unwrap();
    println!("Undo 1: {}", match r { engine::Redraw::Full(_) => "ganz", engine::Redraw::Region(_) => "Bereich", engine::Redraw::Nothing => "nichts" });
    let r = engine::command(&mut s, "edit.undo", "").unwrap();
    if let engine::Redraw::Full(img) = r { println!("Undo 2 ganz, gleich Original: {}", img.rgba == original.rgba) } else { println!("Undo 2: kein Voll-Render") }
    let again = engine::render_rgba(&s.active().unwrap().doc).unwrap();
    println!("render_rgba nach Undo gleich Original: {}", again.rgba == original.rgba);
    let st: serde_json::Value = serde_json::from_str(&engine::state_json(&s, 0)).unwrap();
    println!("Ebenen: {}", st["layers"].as_array().unwrap().len());
    println!("nach 1× Rückgängig: {}", engine::query(&mut s, "layer.pickAt", r#"{"x":100,"y":100,"list":true,"select":false}"#).unwrap());
}
