//! PC-Test: Fett/Kursiv/Unterstrichen/Durchgestrichen setzen und auslesen.
use photocraft_android::engine;

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let mut s = photocraft_engine::Session::new();
    engine::open_and_render(&mut s, "t.psd", &std::fs::read(&a[1]).unwrap()).unwrap();
    engine::command(&mut s, "type.create", r##"{"x":100,"y":200,"text":"Stil Test","size":70,"color":"#ffffff"}"##).unwrap();
    let id = serde_json::from_str::<serde_json::Value>(&engine::state_json(&s, 0)).unwrap()["layers"][0]["id"].clone();
    let r = engine::command(&mut s, "type.setStyle", &format!(r#"{{"layer":{id},"fauxBold":true,"fauxItalic":true,"underline":true,"strikethrough":false}}"#));
    println!("setStyle: {:?}", r.as_ref().map(|_| "ok"));
    let info = engine::query(&mut s, "type.info", &format!(r#"{{"layer":{id}}}"#)).unwrap();
    for k in ["faux_bold", "fauxBold", "faux_italic", "fauxItalic", "underline", "strikethrough"] {
        if let Some(i) = info.find(&format!("\"{k}\"")) { println!("{}", &info[i..(i + 30).min(info.len())]) }
    }
    let img = engine::render_rgba(&s.active().unwrap().doc).unwrap();
    image::save_buffer("style.png", &img.rgba, img.width, img.height, image::ExtendedColorType::Rgba8).unwrap();
}
