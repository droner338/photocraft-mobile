//! PC-Test: Text- und Logo-Vorlage auf verschiedenen Bildgrößen setzen; ein Rückgängig nimmt alles zurück.
use photocraft_android::{engine, stage::Stage};
use serde_json::{Value, json};

fn layers(s: &photocraft_engine::Session) -> Value {
    serde_json::from_str(&engine::state_json(s, 0)).unwrap()
}

fn main() {
    let a: Vec<String> = std::env::args().collect(); // <logo.png> <ausgabeordner>
    for (n, w, h) in [("hoch", 3000u32, 4000u32), ("quer", 4000, 3000), ("klein", 640, 480), ("schmal", 400, 2000)] {
        let png = format!("{}/leer-{n}.png", a[2]);
        image::save_buffer(&png, &vec![90u8; (w * h * 3) as usize], w, h, image::ExtendedColorType::Rgb8).unwrap();
        let mut s = photocraft_engine::Session::new();
        let mut stage = Stage::default();
        engine::open_and_render(&mut s, "leer.png", &std::fs::read(&png).unwrap()).unwrap();
        let st = layers(&s);
        let (side, dpi) = (f64::from(w.min(h)), st["resolution"].as_f64().unwrap());
        let bottom = st["layers"][0]["id"].clone();
        let em = 0.12 * side;
        let text = json!([
            {"id":"layer.select","params":{"layer":bottom}},
            {"id":"type.create","params":{"x":w/2,"y":h/2,"text":"© Meine Fotos 2026","align":"center","size":em*72.0/dpi,"color":"#ffffff"}},
            {"id":"app.place","params":{"rotate":-12.0,"x":["end",0.04],"y":["end",0.05]}},
            {"id":"layer.layerStyle.stroke","params":{"color":"#d9508a","size":em*0.06,"position":"outside","opacity":100},"fit":["size"]},
            {"id":"layer.setProps","params":{"opacity":0.7}}
        ]).to_string();
        stage.apply(&mut s, &text).map(|f| f.image).unwrap();
        println!("{n} text {} past {}", layers(&s)["layers"][0], layers(&s)["past"]);
        let t = std::time::Instant::now();
        let logo = json!([
            {"id":"file.placeEmbedded","params":{"path":a[1],"smartObject":true}},
            {"id":"app.place","params":{"rotate":20.0,"width":0.25,"x":["start",0.03],"y":["center",-0.2]}},
            {"id":"layer.setProps","params":{"opacity":0.5}}
        ]).to_string();
        let img = stage.apply(&mut s, &logo).map(|f| f.image).unwrap().reduced(700);
        let top = layers(&s)["layers"][0].clone();
        println!("{n} logo {top} past {} {:?}", layers(&s)["past"], t.elapsed());
        image::save_buffer(format!("{}/preset-{n}.png", a[2]), &img.rgba, img.width, img.height, image::ExtendedColorType::Rgba8).unwrap();
        println!("{}", engine::query(&mut s, "app.exportEmbedded", &json!({"layer":top["id"],"path":format!("{}/zurueck.png", a[2])}).to_string()).unwrap());
        assert_eq!(std::fs::read(&a[1]).unwrap(), std::fs::read(format!("{}/zurueck.png", a[2])).unwrap());
        for ext in ["psd", "pcraft"] {
        engine::query(&mut s, "file.saveACopy", &json!({"path": format!("{}/logo-{n}.{ext}", a[2])}).to_string()).unwrap();
        // Aus der wieder geöffneten PSD oder Zwischensicherung muss dieselbe Datei herauskommen.
        let mut again = photocraft_engine::Session::new();
        engine::open_and_render(&mut again, &format!("logo.{ext}"), &std::fs::read(format!("{}/logo-{n}.{ext}", a[2])).unwrap()).unwrap();
        let id = layers(&again)["layers"][0]["id"].clone();
        engine::query(&mut again, "app.exportEmbedded", &json!({"layer":id,"path":format!("{}/psd.png", a[2])}).to_string()).unwrap();
        assert_eq!(std::fs::read(&a[1]).unwrap(), std::fs::read(format!("{}/psd.png", a[2])).unwrap());
        }
        engine::command(&mut s, "edit.undo", "{}").unwrap();
        assert_eq!(layers(&s)["layers"].as_array().unwrap().len(), 2, "ein Rückgängig entfernt das Logo");
        engine::command(&mut s, "edit.undo", "{}").unwrap();
        assert_eq!(layers(&s)["layers"].as_array().unwrap().len(), 1, "ein Rückgängig entfernt den Text");
    }
}
