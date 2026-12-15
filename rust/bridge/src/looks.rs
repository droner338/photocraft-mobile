//! Fertige Looks: kleine Farbrezepte, aus denen eine Farbtabelle (3D-LUT) für eine Korrekturebene entsteht.

type Rgb = [f32; 3];

/// Ein Farbrezept. Alle Werte wirken auf sRGB 0..1; der Vorgabewert ändert nichts.
#[derive(Clone, Copy)]
pub struct Look {
    pub id: &'static str,
    /// Gamma: unter 1 heller, über 1 dunkler.
    gamma: f32,
    /// -1..1, negativ = flacher.
    contrast: f32,
    sat: f32,
    /// Schiebt Rot und Orange Richtung Rosa.
    pink: f32,
    /// Nimmt Gelb aus hellen Flächen (0..1).
    less_yellow: f32,
    /// Dämpft Grün (0..1).
    less_green: f32,
    shadows: Rgb,
    highlights: Rgb,
    /// So hell wird Schwarz.
    lift: f32,
    /// So hell bleibt Weiß.
    white: f32,
}

const NONE: Look = Look {
    id: "",
    gamma: 1.0,
    contrast: 0.0,
    sat: 1.0,
    pink: 0.0,
    less_yellow: 0.0,
    less_green: 0.0,
    shadows: [0.0; 3],
    highlights: [0.0; 3],
    lift: 0.0,
    white: 1.0,
};

pub const LOOKS: &[Look] = &[
    Look { id: "rose", gamma: 0.74, sat: 0.98, pink: 0.42, less_yellow: 0.6, less_green: 0.3, shadows: [0.07, 0.0, 0.025], highlights: [0.035, -0.02, 0.005], lift: 0.05, ..NONE },
    Look { id: "erdbeere", gamma: 0.74, contrast: -0.05, sat: 0.96, pink: 0.22, less_yellow: 0.3, shadows: [0.07, 0.015, 0.015], highlights: [0.03, -0.01, -0.015], lift: 0.06, ..NONE },
    Look { id: "wolke", gamma: 0.68, sat: 0.9, pink: 0.2, less_yellow: 0.8, shadows: [0.01, 0.0, 0.03], highlights: [0.0, 0.0, 0.015], lift: 0.015, ..NONE },
    Look { id: "klar", gamma: 0.66, contrast: 0.15, sat: 0.98, less_yellow: 0.55, highlights: [0.01, 0.01, 0.015], ..NONE },
    Look { id: "schnee", gamma: 0.66, contrast: -0.02, sat: 0.84, pink: 0.35, less_yellow: 0.9, less_green: 0.3, shadows: [0.0, 0.015, 0.04], highlights: [-0.02, 0.01, 0.03], lift: 0.05, ..NONE },
    Look { id: "eisblau", gamma: 0.72, sat: 0.88, pink: 0.35, less_yellow: 0.95, shadows: [-0.02, 0.015, 0.11], highlights: [-0.06, 0.0, 0.06], lift: 0.06, ..NONE },
    Look { id: "puder", gamma: 0.84, contrast: -0.08, sat: 0.76, pink: 0.12, less_yellow: 0.35, shadows: [0.03, 0.015, 0.015], highlights: [0.01, -0.005, -0.008], lift: 0.05, white: 0.98, ..NONE },
    Look { id: "sand", gamma: 0.78, contrast: -0.06, sat: 0.82, shadows: [0.04, 0.02, 0.0], highlights: [0.015, 0.0, -0.035], lift: 0.05, white: 0.99, ..NONE },
    Look { id: "honig", gamma: 0.8, contrast: 0.08, sat: 1.08, shadows: [0.04, 0.01, -0.02], highlights: [0.03, 0.01, -0.07], lift: 0.02, ..NONE },
    Look { id: "automat", gamma: 0.8, contrast: 0.4, sat: 0.72, less_yellow: 0.35, shadows: [0.0, 0.0, 0.015], lift: 0.03, white: 0.99, ..NONE },
    Look { id: "film35", gamma: 0.9, contrast: 0.18, sat: 0.85, shadows: [-0.01, 0.035, 0.025], highlights: [0.02, 0.008, -0.04], lift: 0.06, white: 0.975, ..NONE },
    Look { id: "kino", gamma: 1.0, contrast: 0.25, sat: 0.95, shadows: [-0.05, 0.015, 0.05], highlights: [0.04, 0.0, -0.05], lift: 0.02, white: 0.98, ..NONE },
    Look { id: "daemmerung", gamma: 1.45, contrast: 0.02, sat: 0.72, shadows: [0.02, 0.025, 0.015], highlights: [-0.01, 0.015, -0.05], lift: 0.045, white: 0.95, ..NONE },
    Look { id: "mono", gamma: 0.82, contrast: 0.3, sat: 0.0, shadows: [0.01, 0.005, 0.0], highlights: [0.0, -0.003, -0.01], lift: 0.04, white: 0.985, ..NONE },
];

fn luma(c: Rgb) -> f32 {
    0.299 * c[0] + 0.587 * c[1] + 0.114 * c[2]
}

impl Look {
    pub fn map(&self, c: Rgb) -> Rgb {
        let mut c = c.map(|v| {
            let v = v.clamp(0.0, 1.0).powf(self.gamma);
            let s = v * v * (3.0 - 2.0 * v);
            if self.contrast >= 0.0 { v + (s - v) * self.contrast } else { v + (0.5 - v) * -self.contrast }
        });
        let red = (c[0] - c[1].max(c[2])).max(0.0);
        let yellow = (c[0].min(c[1]) - c[2]).max(0.0);
        let green = (c[1] - c[0].max(c[2])).max(0.0);
        c[2] += red * self.pink + yellow * self.less_yellow;
        c[0] += green * self.less_green * 0.5;
        c[2] += green * self.less_green * 0.5;
        let y = luma(c);
        let t = y.clamp(0.0, 1.0);
        // Schatten- und Lichterfarbe laufen zu reinem Schwarz und Weiß hin sanft aus.
        let (dark, light) = ((1.0 - t) * (1.0 - t), t * t * (1.0 - 0.45 * t * t));
        std::array::from_fn(|i| {
            let v = y + (c[i] - y) * self.sat + self.shadows[i] * dark + self.highlights[i] * light;
            (self.lift + v * (self.white - self.lift)).clamp(0.0, 1.0)
        })
    }

    /// Farbtabelle im `.cube`-Format.
    pub fn cube(&self) -> String {
        const N: usize = 25;
        let mut out = format!("LUT_3D_SIZE {N}\n");
        let at = |i: usize| i as f32 / (N - 1) as f32;
        for b in 0..N {
            for g in 0..N {
                for r in 0..N {
                    let [x, y, z] = self.map([at(r), at(g), at(b)]);
                    out.push_str(&format!("{x:.5} {y:.5} {z:.5}\n"));
                }
            }
        }
        out
    }
}

pub fn find(id: &str) -> Option<&'static Look> {
    LOOKS.iter().find(|l| l.id == id)
}
