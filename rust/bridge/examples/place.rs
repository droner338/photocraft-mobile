//! PC-Test: PNG als Ebene einfügen, verschieben/skalieren, Filter auf Ebene.
use photocraft_android::engine;

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let mut s = photocraft_engine::Session::new();
    engine::open_and_render(&mut s, "t.psd", &std::fs::read(&a[1]).unwrap()).unwrap();
    let r = engine::command(&mut s, "file.placeEmbedded", &format!(r#"{{"path":{:?},"smartObject":true}}"#, a[2]));
    println!("place: {:?}", r.as_ref().err());
    let st: serde_json::Value = serde_json::from_str(&engine::state_json(&s, 0)).unwrap();
    let top = &st["layers"][0];
    println!("oberste: {} {} aktiv={}", top["name"], top["kind"], st["active"]);
    let id = top["id"].clone();
    let r = engine::command(&mut s, "edit.transform", &format!(r#"{{"layer":{id},"dx":-100,"dy":50,"scaleX":50,"scaleY":50,"rotate":10,"coalesce":"p"}}"#));
    println!("transform: {:?}", r.as_ref().err());
    let st: serde_json::Value = serde_json::from_str(&engine::state_json(&s, 0)).unwrap();
    println!("Art danach: {}", st["layers"][0]["kind"]);
    println!("pick: {}", engine::query(&mut s, "layer.pickAt", r#"{"x":300,"y":300,"list":true,"select":false}"#).unwrap());
    let bottom = st["layers"].as_array().unwrap().last().unwrap()["id"].clone();
    engine::command(&mut s, "layer.select", &format!(r#"{{"layer":{bottom}}}"#)).unwrap();
    for (c, p) in [("filter.blur.gaussianBlur", r#"{"radius":3}"#), ("filter.noise.addNoise", r#"{"amount":6,"monochromatic":true}"#)] {
        println!("{c}: {:?}", engine::command(&mut s, c, p).err());
    }
    let img = engine::render_rgba(&s.active().unwrap().doc).unwrap();
    image::save_buffer("place.png", &img.rgba, img.width, img.height, image::ExtendedColorType::Rgba8).unwrap();
}
