//! PC-Test für M5: Export als JPG/PNG/PSD per file.saveACopy, PSD wieder öffnen.
use photocraft_android::engine;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let out = std::path::Path::new(&args[2]);
    let mut s = photocraft_engine::Session::new();
    engine::open_and_render(&mut s, "t.psd", &std::fs::read(&args[1]).unwrap()).unwrap();
    engine::command(&mut s, "type.create", r##"{"x":50,"y":100,"text":"Export","size":60,"color":"#ffffff"}"##).unwrap();
    for (ext, extra) in [("jpg", r#","quality":10"#), ("png", ""), ("psd", "")] {
        let p = out.join(format!("m5-export.{ext}"));
        let _ = std::fs::remove_file(&p);
        let t = std::time::Instant::now();
        let json = format!(r#"{{"path":{}{extra}}}"#, serde_json::to_string(p.to_str().unwrap()).unwrap());
        let r = engine::query(&mut s, "file.saveACopy", &json).unwrap_or_else(|e| panic!("{ext}: {e}"));
        println!("{ext}: {} KB in {} ms  {r}", std::fs::metadata(&p).unwrap().len() / 1024, t.elapsed().as_millis());
    }
    let mut s2 = photocraft_engine::Session::new();
    let img = engine::open_and_render(&mut s2, "m5-export.psd", &std::fs::read(out.join("m5-export.psd")).unwrap()).unwrap();
    let st: serde_json::Value = serde_json::from_str(&engine::state_json(&s2, 0)).unwrap();
    let names: Vec<_> = st["layers"].as_array().unwrap().iter().map(|l| format!("{} ({})", l["name"].as_str().unwrap(), l["kind"].as_str().unwrap())).collect();
    println!("PSD wieder geöffnet: {}×{}, Ebenen: {}", img.width, img.height, names.join(", "));
}
