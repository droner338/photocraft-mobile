//! Prints engine command param docs: cargo run --example cmddoc -- <prefix>...
fn main() {
    let mut s = photocraft_engine::Session::new();
    let list = s.execute("command.list", serde_json::json!({})).expect("command.list");
    let prefixes: Vec<String> = std::env::args().skip(1).collect();
    let arr = list.as_array().cloned().or_else(|| list.get("commands").and_then(|c| c.as_array()).cloned()).unwrap_or_default();
    if arr.is_empty() { println!("{}", serde_json::to_string(&list).unwrap().chars().take(2000).collect::<String>()); }
    for c in arr {
        let id = c.get("id").and_then(|v| v.as_str()).unwrap_or("");
        if prefixes.iter().any(|p| id == p || (p.ends_with('*') && id.starts_with(&p[..p.len()-1]))) {
            println!("## {id}\n{}\n", c.get("params").map(|p| p.to_string()).unwrap_or_default());
        }
    }
}
