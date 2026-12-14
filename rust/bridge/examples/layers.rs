//! PC-Test für M3: Ebenen-Befehle und Teil-Neuzeichnen.
//! Prüft nach jedem Befehl, dass „altes Bild + Teil-Update“ pixelgleich mit einem kompletten Neu-Rendern ist.
//! Aufruf: cargo run --release --example layers -- <psd>

use photocraft_android::engine::{self, Redraw};

fn main() {
    let path = std::env::args().nth(1).expect("PSD-Pfad");
    let bytes = std::fs::read(&path).expect("lesen");
    let mut s = photocraft_engine::Session::new();
    let mut shown = engine::open_and_render(&mut s, "test.psd", &bytes).expect("öffnen");
    let state: serde_json::Value = serde_json::from_str(&engine::state_json(&s, 0)).unwrap();
    println!("Ebenen (oben zuerst):");
    for l in state["layers"].as_array().unwrap() {
        println!("  {:>3} {:<14} {:<6} sichtbar={} {}% {}", l["id"], l["name"].as_str().unwrap(), l["kind"].as_str().unwrap(), l["visible"], l["opacity"], l["blend"].as_str().unwrap());
    }
    let id = |name: &str| state["layers"].as_array().unwrap().iter().find(|l| l["name"] == name).unwrap()["id"].as_u64().unwrap();
    let (kreis, balken) = (id("Kreis"), id("Balken"));

    let steps = [
        ("layer.setProps", format!(r#"{{"layer":{kreis},"visible":false}}"#)),
        ("layer.setProps", format!(r#"{{"layer":{balken},"opacity":0.3}}"#)),
        ("layer.setProps", format!(r#"{{"layer":{balken},"blend":"difference"}}"#)),
        ("edit.undo", String::new()),
        ("edit.undo", String::new()),
        ("edit.redo", String::new()),
        ("layer.select", format!(r#"{{"layer":{balken}}}"#)),
        ("layer.arrange.sendBackward", String::new()),
        ("layer.new.layer", r#"{"name":"Neu"}"#.to_string()),
        ("layer.delete", String::new()),
    ];
    let mut failures = 0;
    for (cmd, params) in steps {
        let t = std::time::Instant::now();
        let redraw = engine::command(&mut s, cmd, &params).unwrap_or_else(|e| panic!("{cmd}: {e}"));
        let kind = match redraw {
            Redraw::Nothing => "nichts".to_string(),
            Redraw::Region(p) => {
                let r = format!("Bereich {}×{} bei {},{}", p.image.width, p.image.height, p.x, p.y);
                let stride = shown.width as usize * 4;
                for row in 0..p.image.height as usize {
                    let src = row * p.image.width as usize * 4;
                    let dst = (p.y as usize + row) * stride + p.x as usize * 4;
                    shown.rgba[dst..dst + p.image.width as usize * 4].copy_from_slice(&p.image.rgba[src..src + p.image.width as usize * 4]);
                }
                r
            }
            Redraw::Full(img) => {
                shown = img;
                "ganz".to_string()
            }
        };
        let truth = engine::render_rgba(&s.active().unwrap().doc).unwrap();
        let ok = truth.rgba == shown.rgba;
        failures += usize::from(!ok);
        println!("{cmd:<28} {:>5} ms  neu gezeichnet: {kind:<28} {}", t.elapsed().as_millis(), if ok { "OK" } else { "FALSCH" });
    }
    let st: serde_json::Value = serde_json::from_str(&engine::state_json(&s, 0)).unwrap();
    println!("Ende: {} Ebenen, Rückgängig={}, Wiederholen={}", st["layers"].as_array().unwrap().len(), st["canUndo"], st["canRedo"]);
    assert_eq!(failures, 0, "Teil-Neuzeichnen weicht ab");
}
