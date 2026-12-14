//! PC-Test: eigene Schrift registrieren, Text damit setzen, Deckkraft der Textebene ändern.
//! Aufruf: cargo run --release --example fonts -- <schrift.ttf> <psd> <ausgabe.png>
use photocraft_android::engine;

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let families = engine::register_font(std::fs::read(&a[1]).unwrap());
    println!("Familien: {families:?}");
    let mut s = photocraft_engine::Session::new();
    engine::open_and_render(&mut s, "t.psd", &std::fs::read(&a[2]).unwrap()).unwrap();
    let p = serde_json::json!({"x":60,"y":200,"text":"Eigene Schrift","size":90,"color":"#ffffff","font":families[0]});
    engine::command(&mut s, "type.create", &p.to_string()).unwrap();
    let st: serde_json::Value = serde_json::from_str(&engine::state_json(&s, 0)).unwrap();
    let id = st["layers"].as_array().unwrap().iter().find(|l| l["active"] == true).unwrap()["id"].clone();
    engine::command(&mut s, "layer.setProps", &format!(r#"{{"layer":{id},"opacity":0.5}}"#)).unwrap();
    let info: serde_json::Value = serde_json::from_str(&engine::query(&mut s, "type.info", "{}").unwrap()).unwrap();
    println!("type.info: {}", info.to_string().chars().take(600).collect::<String>());
    let img = engine::render_rgba(&s.active().unwrap().doc).unwrap();
    image::save_buffer(&a[3], &img.rgba, img.width, img.height, image::ColorType::Rgba8).unwrap();
}
