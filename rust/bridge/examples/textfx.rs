//! PC-Test: Text wie aus der App anlegen, Schattenrichtung, Transparenz, gedrehter Text in der Vorschau.
use photocraft_android::{engine, stage::Stage};
use serde_json::{Value, json};

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let mut s = photocraft_engine::Session::new();
    engine::open_and_render(&mut s, "t.psd", &std::fs::read(&a[1]).unwrap()).unwrap();
    let st: Value = serde_json::from_str(&engine::state_json(&s, 0)).unwrap();
    let dpi = st["resolution"].as_f64().unwrap();
    for l in st["layers"].as_array().unwrap() {
        if l["id"] == 5 || l["id"] == 4 || l["id"] == 3 { engine::command(&mut s, "layer.setProps", &json!({"layer":l["id"],"visible":false}).to_string()).unwrap(); }
    }
    engine::command(&mut s, "layer.select", r#"{"layer":4}"#).unwrap();
    engine::command(&mut s, "type.create", &json!({"x":2000,"y":1500,"text":"Sommer","align":"center","size":500.0*72.0/dpi,"color":"#ffffff","fauxBold":false,"underline":false}).to_string()).unwrap();
    let top = |s: &photocraft_engine::Session| serde_json::from_str::<Value>(&engine::state_json(s, 0)).unwrap()["layers"].as_array().unwrap().iter().find(|l| l["kind"] == "Type").unwrap().clone();
    let id = top(&s)["id"].clone();
    println!("{}", top(&s)["bounds"]);
    engine::command(&mut s, "edit.transform", &json!({"layer":id,"dx":0,"dy":0,"rotate":20,"scaleX":130,"scaleY":130,"coalesce":"x"}).to_string()).unwrap();
    println!("{} {}", top(&s)["bounds"], top(&s)["text"]);
    let (x, y) = (12.0f64, 4.0f64);
    let mut stage = Stage::default();
    for (n, neon) in [("weich", 5.0), ("neon", 35.0)] {
        let js = json!([
            {"id":"layer.layerStyle.dropShadow","params":{"layer":id,"color":"#000000","angle":y.atan2(-x).to_degrees(),"distance":650.0*x.hypot(y)/100.0,"useGlobalLight":false,"spread":0,"size":20,"opacity":90},"px":["size","distance"]},
            {"id":"layer.layerStyle.outerGlow","params":{"layer":id,"color":"#ec407a","size":150,"spread":neon,"opacity":90,"blend":"normal","technique":"softer"},"px":["size","distance"]},
            {"id":"layer.setProps","params":{"layer":id,"opacity":0.8}},
            {"id":"type.edit","params":{"layer":id,"runs":[{"start":0,"end":6,"color":"#ffff00","size":400.0*72.0/dpi}]}}
        ]).to_string();
        let img = stage.preview(&s, &js).unwrap();
        image::save_buffer(format!("{}/fx-{n}-v.png", a[2]), &img.rgba, img.width, img.height, image::ExtendedColorType::Rgba8).unwrap();
        let img = stage.apply(&mut s, &js).unwrap().image.reduced(1400);
        image::save_buffer(format!("{}/fx-{n}-e.png", a[2]), &img.rgba, img.width, img.height, image::ExtendedColorType::Rgba8).unwrap();
    }
}
