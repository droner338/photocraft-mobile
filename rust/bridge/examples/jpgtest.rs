//! PC-Test: JPG-Export in mehreren Stufen gegen die Engine; durchsichtige Bilder müssen abgelehnt werden.
use photocraft_android::{engine, export};
use serde_json::json;
use std::time::Instant;

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let mut s = photocraft_engine::Session::new();
    s.edit_prefs(|p| { p.performance.memory_usage_mb = 4096; p.performance.memory_usage_percent = None; });
    engine::open(&mut s, "t.jpg", &std::fs::read(&a[1]).unwrap()).unwrap();
    s.execute("type.create", json!({"text":"Sommer","x":200,"y":900,"size":100,"color":"#ff0040"})).unwrap();
    let doc = s.active().unwrap().doc.clone();
    let run = |ext: &str, q: f64, name: &str| {
        let t = Instant::now();
        let b = export::encode(&doc, ext, Some(q), "2026:12:16 10:20:30", "+01:00").unwrap().unwrap();
        println!("{name}: {} ms, {:.1} MB", t.elapsed().as_millis(), b.len() as f64 / 1048576.0);
        std::fs::write(format!("{}/{name}", a[2]), b).unwrap();
    };
    run("png", 12.0, "wahr.png");
    for q in [8.0, 9.0, 10.0, 10.5, 10.99, 11.0, 11.5, 12.0] { run("photo", q, &format!("neu-{q}.jpg")); }
    for q in [10.5, 11.0, 11.5, 11.9, 12.0] { run("compact", q, &format!("kompakt-{q}.jpg")); }
    for (q, sub) in [(10.0, true), (11.0, false)] {
        let mut o = photocraft_io::ExportOptions::default();
        o.encode.jpeg_quality = photocraft_engine::file_cmds::jpeg_quality(q);
        o.encode.jpeg_chroma_subsampling = sub;
        let t = Instant::now();
        let b = photocraft_io::export(&doc, "jpg", &o).unwrap().bytes;
        println!("Engine {q}: {} ms", t.elapsed().as_millis());
        std::fs::write(format!("{}/engine-{q}.jpg", a[2]), b).unwrap();
    }
    let mut clear = photocraft_doc::Document::clone(&doc);
    clear.layers = clear.layers.iter().skip(1).cloned().collect::<Vec<_>>().into();
    assert!(export::encode(&clear, "photo", Some(11.0), "2026:12:16 10:20:30", "+01:00").unwrap().is_none());
    assert!(export::encode(&clear, "jpg", Some(11.0), "2026:12:16 10:20:30", "+01:00").unwrap().is_some());
    println!("Durchsichtig: abgelehnt, wie gewollt");
}
