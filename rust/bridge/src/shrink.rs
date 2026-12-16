//! Verkleinert ein Bild, während es streifenweise von oben nach unten ankommt (Lanczos, dieselbe Rechnung wie in
//! Bildbearbeitungen üblich). Im Speicher liegen nur das kleine Ergebnis und die gerade offenen Zeilen.

use rayon::prelude::*;

const RADIUS: f64 = 3.0;

/// Erster Bildpunkt und Gewichte der Quelle für einen Bildpunkt des Ergebnisses.
type Taps = (usize, Vec<f32>);

pub struct Shrink {
    stride: usize,
    across: Vec<Taps>,
    down: Vec<Taps>,
    open: Vec<Vec<f32>>,
    seen: usize,
    out: Vec<u8>,
}

impl Shrink {
    pub fn new((w, h): (usize, usize), (to_w, to_h): (usize, usize)) -> Shrink {
        Shrink { stride: w * 3, across: taps(w, to_w), down: taps(h, to_h), open: vec![Vec::new(); to_h], seen: 0, out: vec![0; to_w * 3 * to_h] }
    }

    /// Die nächsten ganzen Zeilen der Quelle.
    pub fn push(&mut self, rgb: &[u8]) {
        let wide = self.across.len() * 3;
        let rows = rgb.len() / self.stride;
        let mut thin = vec![0f32; wide * rows];
        thin.par_chunks_mut(wide).zip(rgb.par_chunks(self.stride)).for_each(|(to, from)| {
            for (t, (start, weights)) in to.as_chunks_mut::<3>().0.iter_mut().zip(&self.across) {
                for (p, k) in from[start * 3..].as_chunks::<3>().0.iter().zip(weights) {
                    for c in 0..3 {
                        t[c] += f32::from(p[c]) * k;
                    }
                }
            }
        });
        let (from, to) = (self.seen, self.seen + rows);
        self.seen = to;
        self.out.par_chunks_mut(wide).zip(&mut self.open).zip(&self.down).for_each(|((out, sum), (start, weights))| {
            let (a, b) = (from.max(*start), to.min(start + weights.len()));
            if a >= b {
                return;
            }
            sum.resize(wide, 0.0);
            for y in a..b {
                let k = weights[y - start];
                let row = &thin[(y - from) * wide..(y - from + 1) * wide];
                sum.iter_mut().zip(row).for_each(|(s, v)| *s += v * k);
            }
            if b == start + weights.len() {
                out.iter_mut().zip(&*sum).for_each(|(o, s)| *o = s.round().clamp(0.0, 255.0) as u8);
                *sum = Vec::new();
            }
        });
    }

    pub fn finish(self) -> Vec<u8> {
        self.out
    }
}

fn taps(from: usize, to: usize) -> Vec<Taps> {
    let scale = from as f64 / to as f64;
    let wide = scale.max(1.0);
    let sinc = |x: f64| if x == 0.0 { 1.0 } else { (std::f64::consts::PI * x).sin() / (std::f64::consts::PI * x) };
    (0..to)
        .map(|i| {
            let mid = (i as f64 + 0.5) * scale;
            let start = (mid - RADIUS * wide).round().max(0.0) as usize;
            let end = ((mid + RADIUS * wide).round() as usize).min(from);
            let raw: Vec<f64> = (start..end)
                .map(|x| {
                    let d = (x as f64 + 0.5 - mid) / wide;
                    if d.abs() < RADIUS { sinc(d) * sinc(d / RADIUS) } else { 0.0 }
                })
                .collect();
            let sum: f64 = raw.iter().sum();
            (start, raw.iter().map(|v| (v / sum) as f32).collect())
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn flaechen_bleiben_und_streifen_sind_egal() {
        let (w, h) = (301, 200);
        assert!(Shrink::new((w, h), (100, 66)).down.iter().all(|(_, k)| (k.iter().sum::<f32>() - 1.0).abs() < 1e-5));
        let rgb: Vec<u8> = (0..w * h * 3).map(|i| (i * 7919 % 251) as u8).collect();
        let run = |rows: usize, data: &[u8]| {
            let mut s = Shrink::new((w, h), (100, 66));
            data.chunks(w * 3 * rows).for_each(|c| s.push(c));
            s.finish()
        };
        assert_eq!(run(h, &rgb), run(17, &rgb));
        assert!(run(64, &vec![200; w * h * 3]).iter().all(|v| *v == 200));
    }
}
