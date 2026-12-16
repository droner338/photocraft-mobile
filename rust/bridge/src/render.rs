//! Canvas-Renderer: zeigt das zusammengesetzte Bild über wgpu/Vulkan in einer Android-SurfaceView.
//!
//! Läuft auf einem eigenen Thread. Kotlin schickt nur Befehle (Fläche, Größe, Ansicht, Bild);
//! gezeichnet wird erst, wenn alle anstehenden Befehle verarbeitet sind. So wird bei schnellen
//! Gesten nie ein veralteter Zwischenstand gezeichnet.

use std::sync::mpsc::{Receiver, Sender, SyncSender, channel};
use std::sync::{Mutex, OnceLock};

use bytemuck::{Pod, Zeroable};
use ndk::native_window::NativeWindow;

use crate::engine::Image;
use crate::stage::{Detail, Frame, Lift};

/// Befehle an den Render-Thread.
pub enum Cmd {
    /// Neue Zeichenfläche. Die alte wird vorher freigegeben.
    Surface(NativeWindow),
    /// Fläche verschwindet; die Antwort kommt, wenn sie nicht mehr benutzt wird.
    SurfaceGone(SyncSender<()>),
    Resize(u32, u32),
    /// Bildpunkt (x, y) erscheint auf dem Schirm bei (x·scale + ox, y·scale + oy).
    View { scale: f32, ox: f32, oy: f32 },
    /// Neues Bild; ist es kleiner als das Dokument, wird es auf dessen Größe gezogen.
    Image(Frame),
    /// Scharfer Ausschnitt über dem Bild; gilt bis zum nächsten Bild oder Teil-Update.
    Detail(Option<Detail>),
    /// Angehobene Ebene; zu sehen ab dem ersten [`Cmd::LiftMove`] und bis zum nächsten Bild oder Teil-Update.
    Lift(Lift),
    /// Abbildung `[a, b, c, d, e, f]` auf die neue Lage: x' = a·x + c·y + e, y' = b·x + d·y + f. `None`: wieder weg.
    LiftMove(Option<[f32; 6]>),
    /// Ersetzt einen Bereich des aktuellen Bildes.
    Patch(crate::engine::Patch),
    /// Vorschau (beliebige Auflösung), über die ganze Bildfläche gezogen; `None` = wegnehmen.
    /// Ein neues Bild oder ein Teil-Update beendet sie von selbst.
    Preview(Option<Image>),
    /// Bild im Zustand beim Öffnen, für den Vorher-Vergleich.
    Original(Image),
    /// Statt des Bildes das Original zeigen.
    Compare(bool),
}

static RENDER: OnceLock<Mutex<Sender<Cmd>>> = OnceLock::new();

pub fn send(cmd: Cmd) {
    let tx = RENDER.get_or_init(|| {
        let (tx, rx) = channel();
        std::thread::Builder::new().name("pc-render".into()).spawn(move || Renderer::run(rx)).expect("Render-Thread starten");
        Mutex::new(tx)
    });
    if let Ok(tx) = tx.lock() {
        let _ = tx.send(cmd);
    }
}

#[repr(C)]
#[derive(Clone, Copy, Pod, Zeroable)]
struct ViewUniform {
    viewport: [f32; 2],
    scale: f32,
    _pad0: f32,
    offset: [f32; 2],
    _pad1: [f32; 2],
}

#[repr(C)]
#[derive(Clone, Copy, Pod, Zeroable)]
struct Vertex {
    pos: [f32; 2],
    uv: [f32; 2],
}

/// Ein Bildausschnitt als eigene Textur (große Bilder überschreiten die Texturgröße der GPU).
struct Tile {
    bind_group: wgpu::BindGroup,
    vertices: wgpu::Buffer,
    texture: wgpu::Texture,
    /// Lage im Bild.
    x0: u32,
    y0: u32,
    w: u32,
    h: u32,
    /// CPU-Kopie aller Mip-Stufen, damit Teil-Updates die Stufen darunter neu berechnen können.
    levels: Vec<Vec<u8>>,
}

struct Lifted {
    under: Option<Tile>,
    sprite: Tile,
    rect: photocraft_doc::Rect,
}

struct Gpu {
    adapter: wgpu::Adapter,
    format: wgpu::TextureFormat,
    device: wgpu::Device,
    queue: wgpu::Queue,
    pipeline: wgpu::RenderPipeline,
    /// Für angehobene Ebenen: durchsichtig über das Bild.
    sprite_pipeline: wgpu::RenderPipeline,
    view_layout_group: wgpu::BindGroup,
    view_buffer: wgpu::Buffer,
    tile_layout: wgpu::BindGroupLayout,
    sampler: wgpu::Sampler,
    /// Für Vorschau und Original: auch vergrößert weich.
    soft_sampler: wgpu::Sampler,
    max_tile: u32,
}

struct Target {
    surface: wgpu::Surface<'static>,
    config: wgpu::SurfaceConfiguration,
    // Muss die Surface überleben.
    _window: NativeWindow,
}

struct Renderer {
    instance: wgpu::Instance,
    gpu: Option<Gpu>,
    target: Option<Target>,
    size: (u32, u32),
    view: ViewUniform,
    tiles: Vec<Tile>,
    pending_image: Option<Image>,
    detail: Option<Tile>,
    lift: Option<Lifted>,
    lift_move: Option<[f32; 6]>,
    /// Größe des aktuellen Bildes in Bildpunkten.
    image_size: (u32, u32),
    preview: Option<Tile>,
    pending_original: Option<Image>,
    original: Option<Tile>,
    comparing: bool,
}

const SHADER: &str = r#"
struct View { viewport: vec2<f32>, scale: f32, _p: f32, offset: vec2<f32>, _q: vec2<f32> };
@group(0) @binding(0) var<uniform> view: View;
@group(1) @binding(0) var tex: texture_2d<f32>;
@group(1) @binding(1) var samp: sampler;

struct VOut { @builtin(position) pos: vec4<f32>, @location(0) uv: vec2<f32> };

@vertex fn vs(@location(0) p: vec2<f32>, @location(1) uv: vec2<f32>) -> VOut {
    let s = p * view.scale + view.offset;
    var o: VOut;
    o.pos = vec4<f32>(s.x / view.viewport.x * 2.0 - 1.0, 1.0 - s.y / view.viewport.y * 2.0, 0.0, 1.0);
    o.uv = uv;
    return o;
}

@fragment fn fs(i: VOut) -> @location(0) vec4<f32> {
    let c = textureSample(tex, samp, i.uv);
    // Schachbrett für Transparenz, fest in Bildschirmpixeln.
    let cell = vec2<i32>(floor(i.pos.xy / 24.0));
    let checker = select(0.78, 0.96, ((cell.x + cell.y) & 1) == 0);
    return vec4<f32>(c.rgb + vec3<f32>(checker) * (1.0 - c.a), 1.0);
}

@fragment fn sprite(i: VOut) -> @location(0) vec4<f32> {
    return textureSample(tex, samp, i.uv);
}
"#;

impl Renderer {
    fn run(rx: Receiver<Cmd>) {
        let mut r = Renderer {
            instance: wgpu::Instance::new(wgpu::InstanceDescriptor { backends: wgpu::Backends::VULKAN, ..wgpu::InstanceDescriptor::new_without_display_handle() }),
            gpu: None,
            target: None,
            size: (1, 1),
            view: ViewUniform { viewport: [1.0, 1.0], scale: 1.0, _pad0: 0.0, offset: [0.0, 0.0], _pad1: [0.0; 2] },
            tiles: Vec::new(),
            pending_image: None,
            detail: None,
            lift: None,
            lift_move: None,
            image_size: (1, 1),
            preview: None,
            pending_original: None,
            original: None,
            comparing: false,
        };
        while let Ok(first) = rx.recv() {
            r.handle(first);
            // Alles Anstehende zuerst abarbeiten, dann einmal zeichnen.
            while let Ok(next) = rx.try_recv() {
                r.handle(next);
            }
            r.draw();
        }
    }

    fn handle(&mut self, cmd: Cmd) {
        match cmd {
            Cmd::Surface(window) => {
                self.target = None;
                if let Err(e) = self.attach(window) {
                    log(&format!("Fläche: {e}"));
                }
            }
            Cmd::SurfaceGone(done) => {
                self.target = None;
                let _ = done.send(());
            }
            Cmd::Resize(w, h) => {
                self.size = (w.max(1), h.max(1));
                self.configure();
            }
            Cmd::View { scale, ox, oy } => {
                self.view.scale = scale;
                self.view.offset = [ox, oy];
            }
            Cmd::Preview(img) => {
                self.preview = match (&self.gpu, img) {
                    (Some(gpu), Some(img)) => {
                        let tile = gpu.make_tile(&img, 0, 0, img.width, img.height, true);
                        gpu.place(&tile, 0.0, 0.0, self.image_size.0 as f32, self.image_size.1 as f32);
                        Some(tile)
                    }
                    _ => None,
                };
            }
            Cmd::Original(img) => {
                self.original = None;
                self.pending_original = Some(img);
            }
            Cmd::Compare(on) => {
                self.comparing = on;
                let Some(gpu) = &self.gpu else { return };
                if !on {
                    return;
                }
                if let Some(img) = self.pending_original.take() {
                    self.original = Some(gpu.make_tile(&img, 0, 0, img.width, img.height, true));
                }
                if let Some(t) = &self.original {
                    // Nach Zuschneiden oder Drehen passt das Seitenverhältnis nicht mehr: mittig einpassen.
                    let (iw, ih) = (self.image_size.0 as f32, self.image_size.1 as f32);
                    let k = (iw / t.w as f32).min(ih / t.h as f32);
                    let (w, h) = (t.w as f32 * k, t.h as f32 * k);
                    // Rundung beim Verkleinern darf keinen Rand lassen.
                    if (w - iw).abs() < iw * 0.005 && (h - ih).abs() < ih * 0.005 {
                        gpu.place(t, 0.0, 0.0, iw, ih);
                    } else {
                        gpu.place(t, (iw - w) / 2.0, (ih - h) / 2.0, w, h);
                    }
                }
            }
            Cmd::Image(img) => {
                self.image_size = img.full;
                self.preview = None;
                self.lift = None;
                self.lift_move = None;
                self.pending_image = Some(img.image);
                self.upload();
                self.set_detail(img.detail);
            }
            Cmd::Detail(d) => self.set_detail(d),
            Cmd::Lift(l) => {
                self.lift = self.gpu.as_ref().filter(|g| l.sprite.image.width.max(l.sprite.image.height) <= g.max_tile).map(|gpu| Lifted {
                    under: l.under.map(|d| gpu.overlay(&d)),
                    sprite: gpu.overlay(&l.sprite),
                    rect: l.sprite.rect,
                });
                self.place_lift();
            }
            Cmd::LiftMove(m) => {
                self.lift_move = m;
                self.place_lift();
            }
            Cmd::Patch(p) => {
                self.preview = None;
                self.detail = None;
                self.lift = None;
                self.lift_move = None;
                if let Some(gpu) = &self.gpu {
                    for tile in &mut self.tiles {
                        gpu.patch_tile(tile, &p);
                    }
                }
            }
        }
    }

    fn set_detail(&mut self, d: Option<Detail>) {
        self.detail = match (&self.gpu, d) {
            (Some(gpu), Some(d)) if d.image.width.max(d.image.height) <= gpu.max_tile => Some(gpu.overlay(&d)),
            _ => None,
        };
    }

    /// Setzt die angehobene Ebene an die Stelle, an die der Finger sie gezogen hat.
    fn place_lift(&mut self) {
        let (Some(gpu), Some(l), Some([a, b, c, d, e, f])) = (&self.gpu, &self.lift, self.lift_move) else { return };
        let r = l.rect;
        let at = |x: i32, y: i32| {
            let (x, y) = (x as f32, y as f32);
            [a * x + c * y + e, b * x + d * y + f]
        };
        gpu.place_quad(&l.sprite, [at(r.x0, r.y0), at(r.x1, r.y0), at(r.x0, r.y1), at(r.x1, r.y1)]);
    }

    fn attach(&mut self, window: NativeWindow) -> Result<(), String> {
        use raw_window_handle::{AndroidDisplayHandle, AndroidNdkWindowHandle, RawDisplayHandle, RawWindowHandle};
        let handle = AndroidNdkWindowHandle::new(window.ptr().cast());
        let target = wgpu::SurfaceTargetUnsafe::RawHandle {
            raw_display_handle: Some(RawDisplayHandle::Android(AndroidDisplayHandle::new())),
            raw_window_handle: RawWindowHandle::AndroidNdk(handle),
        };
        // SAFETY: `window` lebt in `Target` mindestens so lange wie die Surface.
        let surface = unsafe { self.instance.create_surface_unsafe(target) }.map_err(|e| e.to_string())?;
        if self.gpu.is_none() {
            self.gpu = Some(self.create_gpu(&surface)?);
        }
        let gpu = self.gpu.as_ref().expect("gpu");
        let adapter_caps = surface.get_capabilities(&gpu.adapter);
        if !adapter_caps.formats.contains(&gpu.format) {
            return Err(format!("Fläche kann {:?} nicht", gpu.format));
        }
        let config = wgpu::SurfaceConfiguration {
            usage: wgpu::TextureUsages::RENDER_ATTACHMENT,
            format: gpu.format,
            width: self.size.0,
            height: self.size.1,
            present_mode: wgpu::PresentMode::Fifo,
            desired_maximum_frame_latency: 2,
            alpha_mode: adapter_caps.alpha_modes.first().copied().unwrap_or(wgpu::CompositeAlphaMode::Auto),
            view_formats: vec![],
            color_space: wgpu::SurfaceColorSpace::Auto,
        };
        surface.configure(&gpu.device, &config);
        self.target = Some(Target { surface, config, _window: window });
        Ok(())
    }

    fn adapter_for(&self, surface: &wgpu::Surface<'_>) -> Result<wgpu::Adapter, String> {
        pollster::block_on(self.instance.request_adapter(&wgpu::RequestAdapterOptions {
            power_preference: wgpu::PowerPreference::HighPerformance,
            compatible_surface: Some(surface),
            force_fallback_adapter: false,
            apply_limit_buckets: false,
        }))
        .map_err(|e| e.to_string())
    }

    fn create_gpu(&self, surface: &wgpu::Surface<'_>) -> Result<Gpu, String> {
        let adapter = self.adapter_for(surface)?;
        let info = adapter.get_info();
        log(&format!("GPU: {} ({:?})", info.name, info.backend));
        let limits = adapter.limits();
        let (device, queue) = pollster::block_on(adapter.request_device(&wgpu::DeviceDescriptor {
            label: Some("photocraft-canvas"),
            required_limits: limits.clone(),
            ..Default::default()
        }))
        .map_err(|e| e.to_string())?;
        // GPU-Fehler protokollieren statt den Render-Thread zu beenden (Standard wäre panic).
        device.on_uncaptured_error(std::sync::Arc::new(|e: wgpu::Error| log(&format!("GPU-Fehler: {e}"))));

        let caps = surface.get_capabilities(&adapter);
        let format = caps
            .formats
            .iter()
            .copied()
            .find(|f| matches!(f, wgpu::TextureFormat::Rgba8Unorm | wgpu::TextureFormat::Bgra8Unorm))
            .or_else(|| caps.formats.first().copied())
            .ok_or("Fläche ohne Format")?;

        let shader = device.create_shader_module(wgpu::ShaderModuleDescriptor { label: Some("canvas"), source: wgpu::ShaderSource::Wgsl(SHADER.into()) });
        let view_layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("view"),
            entries: &[wgpu::BindGroupLayoutEntry {
                binding: 0,
                visibility: wgpu::ShaderStages::VERTEX,
                ty: wgpu::BindingType::Buffer { ty: wgpu::BufferBindingType::Uniform, has_dynamic_offset: false, min_binding_size: None },
                count: None,
            }],
        });
        let tile_layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("tile"),
            entries: &[
                wgpu::BindGroupLayoutEntry {
                    binding: 0,
                    visibility: wgpu::ShaderStages::FRAGMENT,
                    ty: wgpu::BindingType::Texture {
                        sample_type: wgpu::TextureSampleType::Float { filterable: true },
                        view_dimension: wgpu::TextureViewDimension::D2,
                        multisampled: false,
                    },
                    count: None,
                },
                wgpu::BindGroupLayoutEntry {
                    binding: 1,
                    visibility: wgpu::ShaderStages::FRAGMENT,
                    ty: wgpu::BindingType::Sampler(wgpu::SamplerBindingType::Filtering),
                    count: None,
                },
            ],
        });
        let layout = device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
            label: Some("canvas"),
            bind_group_layouts: &[Some(&view_layout), Some(&tile_layout)],
            immediate_size: 0,
        });
        let make_pipeline = |entry: &str, blend: Option<wgpu::BlendState>| device.create_render_pipeline(&wgpu::RenderPipelineDescriptor {
            label: Some("canvas"),
            layout: Some(&layout),
            vertex: wgpu::VertexState {
                module: &shader,
                entry_point: Some("vs"),
                compilation_options: Default::default(),
                buffers: &[Some(wgpu::VertexBufferLayout {
                    array_stride: std::mem::size_of::<Vertex>() as u64,
                    step_mode: wgpu::VertexStepMode::Vertex,
                    attributes: &wgpu::vertex_attr_array![0 => Float32x2, 1 => Float32x2],
                })],
            },
            primitive: wgpu::PrimitiveState::default(),
            depth_stencil: None,
            multisample: wgpu::MultisampleState::default(),
            fragment: Some(wgpu::FragmentState {
                module: &shader,
                entry_point: Some(entry),
                compilation_options: Default::default(),
                targets: &[Some(wgpu::ColorTargetState { format, blend, write_mask: wgpu::ColorWrites::ALL })],
            }),
            multiview_mask: None,
            cache: None,
        });
        let pipeline = make_pipeline("fs", None);
        let sprite_pipeline = make_pipeline("sprite", Some(wgpu::BlendState::PREMULTIPLIED_ALPHA_BLENDING));
        let view_buffer = device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("view"),
            size: std::mem::size_of::<ViewUniform>() as u64,
            usage: wgpu::BufferUsages::UNIFORM | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let view_layout_group = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("view"),
            layout: &view_layout,
            entries: &[wgpu::BindGroupEntry { binding: 0, resource: view_buffer.as_entire_binding() }],
        });
        // Vergrößert: scharfe Pixel (wie in Bildbearbeitungen üblich). Verkleinert: weich über Mipmaps.
        let sampler = device.create_sampler(&wgpu::SamplerDescriptor {
            label: Some("canvas"),
            mag_filter: wgpu::FilterMode::Nearest,
            min_filter: wgpu::FilterMode::Linear,
            mipmap_filter: wgpu::MipmapFilterMode::Linear,
            ..Default::default()
        });
        let soft_sampler = device.create_sampler(&wgpu::SamplerDescriptor {
            label: Some("preview"),
            mag_filter: wgpu::FilterMode::Linear,
            min_filter: wgpu::FilterMode::Linear,
            mipmap_filter: wgpu::MipmapFilterMode::Linear,
            ..Default::default()
        });
        let max_tile = limits.max_texture_dimension_2d.min(8192);
        Ok(Gpu { adapter, format, device, queue, pipeline, sprite_pipeline, view_layout_group, view_buffer, tile_layout, sampler, soft_sampler, max_tile })
    }

    fn configure(&mut self) {
        if let (Some(gpu), Some(t)) = (&self.gpu, &mut self.target) {
            t.config.width = self.size.0;
            t.config.height = self.size.1;
            t.surface.configure(&gpu.device, &t.config);
        }
    }

    /// Lädt ein wartendes Bild in Kacheln mit Mipmaps auf die GPU.
    fn upload(&mut self) {
        let Some(gpu) = &self.gpu else { return };
        let Some(img) = self.pending_image.take() else { return };
        self.tiles.clear();
        let step = gpu.max_tile;
        let small = self.image_size != (img.width, img.height);
        let mut y = 0;
        while y < img.height {
            let th = step.min(img.height - y);
            let mut x = 0;
            while x < img.width {
                let tw = step.min(img.width - x);
                let tile = gpu.make_tile(&img, x, y, tw, th, small);
                if small {
                    let (kx, ky) = (self.image_size.0 as f32 / img.width as f32, self.image_size.1 as f32 / img.height as f32);
                    gpu.place(&tile, x as f32 * kx, y as f32 * ky, tw as f32 * kx, th as f32 * ky);
                }
                self.tiles.push(tile);
                x += tw;
            }
            y += th;
        }
    }

    fn draw(&mut self) {
        if self.pending_image.is_some() {
            self.upload();
        }
        let (Some(gpu), Some(t)) = (&self.gpu, &self.target) else { return };
        let frame = match t.surface.get_current_texture() {
            wgpu::CurrentSurfaceTexture::Success(f) | wgpu::CurrentSurfaceTexture::Suboptimal(f) => f,
            wgpu::CurrentSurfaceTexture::Outdated | wgpu::CurrentSurfaceTexture::Lost => {
                t.surface.configure(&gpu.device, &t.config);
                return;
            }
            _ => return,
        };
        self.view.viewport = [t.config.width as f32, t.config.height as f32];
        gpu.queue.write_buffer(&gpu.view_buffer, 0, bytemuck::bytes_of(&self.view));
        let target = frame.texture.create_view(&wgpu::TextureViewDescriptor::default());
        let mut enc = gpu.device.create_command_encoder(&wgpu::CommandEncoderDescriptor { label: Some("canvas") });
        {
            let mut pass = enc.begin_render_pass(&wgpu::RenderPassDescriptor {
                label: Some("canvas"),
                color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                    view: &target,
                    depth_slice: None,
                    resolve_target: None,
                    ops: wgpu::Operations { load: wgpu::LoadOp::Clear(wgpu::Color { r: 0.955, g: 0.95, b: 0.955, a: 1.0 }), store: wgpu::StoreOp::Store },
                })],
                depth_stencil_attachment: None,
                timestamp_writes: None,
                occlusion_query_set: None,
                multiview_mask: None,
            });
            pass.set_pipeline(&gpu.pipeline);
            pass.set_bind_group(0, &gpu.view_layout_group, &[]);
            let (shown, detail): (&[Tile], _) = match (&self.original, &self.preview) {
                (Some(t), _) if self.comparing => (std::slice::from_ref(t), None),
                (_, Some(t)) => (std::slice::from_ref(t), None),
                _ => (&self.tiles, self.detail.as_ref()),
            };
            for tile in shown.iter().chain(detail) {
                pass.set_bind_group(1, &tile.bind_group, &[]);
                pass.set_vertex_buffer(0, tile.vertices.slice(..));
                pass.draw(0..6, 0..1);
            }
            if let (Some(l), Some(_), false) = (&self.lift, self.lift_move, self.comparing && self.original.is_some()) {
                for (tile, pipeline) in l.under.iter().map(|t| (t, &gpu.pipeline)).chain([(&l.sprite, &gpu.sprite_pipeline)]) {
                    pass.set_pipeline(pipeline);
                    pass.set_bind_group(1, &tile.bind_group, &[]);
                    pass.set_vertex_buffer(0, tile.vertices.slice(..));
                    pass.draw(0..6, 0..1);
                }
            }
        }
        gpu.queue.submit([enc.finish()]);
        gpu.queue.present(frame);
    }
}

impl Gpu {
    fn make_tile(&self, img: &Image, x0: u32, y0: u32, w: u32, h: u32, soft: bool) -> Tile {
        let levels = 32 - w.max(h).leading_zeros();
        let texture = self.device.create_texture(&wgpu::TextureDescriptor {
            label: Some("tile"),
            size: wgpu::Extent3d { width: w, height: h, depth_or_array_layers: 1 },
            mip_level_count: levels,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format: wgpu::TextureFormat::Rgba8Unorm,
            usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
            view_formats: &[],
        });
        // Stufe 0 aus dem Bild ausschneiden, weitere Stufen per 2×2-Mittelwert (Daten sind vormultipliziert).
        let mut level: Vec<u8> = Vec::with_capacity((w * h * 4) as usize);
        let stride = img.width as usize * 4;
        for row in y0..y0 + h {
            let start = row as usize * stride + x0 as usize * 4;
            level.extend_from_slice(&img.rgba[start..start + w as usize * 4]);
        }
        let mut stack = Vec::with_capacity(levels as usize);
        let (mut lw, mut lh) = (w, h);
        for mip in 0..levels {
            self.queue.write_texture(
                wgpu::TexelCopyTextureInfo { texture: &texture, mip_level: mip, origin: wgpu::Origin3d::ZERO, aspect: wgpu::TextureAspect::All },
                &level,
                wgpu::TexelCopyBufferLayout { offset: 0, bytes_per_row: Some(lw * 4), rows_per_image: Some(lh) },
                wgpu::Extent3d { width: lw, height: lh, depth_or_array_layers: 1 },
            );
            if mip + 1 < levels {
                let (nw, nh) = ((lw / 2).max(1), (lh / 2).max(1));
                let next = downsample(&level, lw, lh, nw, nh);
                stack.push(std::mem::replace(&mut level, next));
                (lw, lh) = (nw, nh);
            }
        }
        stack.push(level);
        let view = texture.create_view(&wgpu::TextureViewDescriptor::default());
        let bind_group = self.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("tile"),
            layout: &self.tile_layout,
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: wgpu::BindingResource::TextureView(&view) },
                wgpu::BindGroupEntry { binding: 1, resource: wgpu::BindingResource::Sampler(if soft { &self.soft_sampler } else { &self.sampler }) },
            ],
        });
        let vertices = self.device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("tile"),
            size: 6 * std::mem::size_of::<Vertex>() as u64,
            usage: wgpu::BufferUsages::VERTEX | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let tile = Tile { bind_group, vertices, texture, x0, y0, w, h, levels: stack };
        self.place(&tile, x0 as f32, y0 as f32, w as f32, h as f32);
        tile
    }

    /// Legt fest, welches Rechteck im Bild die Kachel füllt.
    fn place(&self, tile: &Tile, x0: f32, y0: f32, w: f32, h: f32) {
        let (x1, y1) = (x0 + w, y0 + h);
        self.place_quad(tile, [[x0, y0], [x1, y0], [x0, y1], [x1, y1]]);
    }

    /// Kachel für einen Ausschnitt, der über dem Bild liegt.
    fn overlay(&self, d: &Detail) -> Tile {
        let r = d.rect;
        let tile = self.make_tile(&d.image, 0, 0, d.image.width, d.image.height, d.image.width < r.width());
        self.place(&tile, r.x0 as f32, r.y0 as f32, r.width() as f32, r.height() as f32);
        tile
    }

    /// Wie [`Self::place`], mit freien Ecken: oben links, oben rechts, unten links, unten rechts.
    fn place_quad(&self, tile: &Tile, [tl, tr, bl, br]: [[f32; 2]; 4]) {
        let quad = [
            Vertex { pos: tl, uv: [0.0, 0.0] },
            Vertex { pos: tr, uv: [1.0, 0.0] },
            Vertex { pos: bl, uv: [0.0, 1.0] },
            Vertex { pos: bl, uv: [0.0, 1.0] },
            Vertex { pos: tr, uv: [1.0, 0.0] },
            Vertex { pos: br, uv: [1.0, 1.0] },
        ];
        self.queue.write_buffer(&tile.vertices, 0, bytemuck::cast_slice(&quad));
    }

    /// Übernimmt den Teil von `p`, der in `tile` liegt, und rechnet die Mip-Stufen nur dort neu.
    fn patch_tile(&self, tile: &mut Tile, p: &crate::engine::Patch) {
        // Schnitt in Kachelkoordinaten.
        let x0 = p.x.max(tile.x0);
        let y0 = p.y.max(tile.y0);
        let x1 = (p.x + p.image.width).min(tile.x0 + tile.w);
        let y1 = (p.y + p.image.height).min(tile.y0 + tile.h);
        if x0 >= x1 || y0 >= y1 {
            return;
        }
        let (mut rx0, mut ry0, mut rx1, mut ry1) = (x0 - tile.x0, y0 - tile.y0, x1 - tile.x0, y1 - tile.y0);
        {
            let level = &mut tile.levels[0];
            let row_bytes = ((rx1 - rx0) * 4) as usize;
            for y in ry0..ry1 {
                let src = ((y + tile.y0 - p.y) * p.image.width + (rx0 + tile.x0 - p.x)) as usize * 4;
                let dst = (y * tile.w + rx0) as usize * 4;
                level[dst..dst + row_bytes].copy_from_slice(&p.image.rgba[src..src + row_bytes]);
            }
        }
        let (mut lw, mut lh) = (tile.w, tile.h);
        for mip in 0..tile.levels.len() {
            if mip > 0 {
                let (pw, ph) = (lw, lh);
                (lw, lh) = ((lw / 2).max(1), (lh / 2).max(1));
                (rx0, ry0, rx1, ry1) = (rx0 / 2, ry0 / 2, rx1.div_ceil(2).min(lw), ry1.div_ceil(2).min(lh));
                // Am Rand ungerader Stufen kann der Bereich leer werden; dann bleiben auch alle kleineren Stufen gleich.
                if rx0 >= rx1 || ry0 >= ry1 {
                    break;
                }
                let (prev, rest) = tile.levels.split_at_mut(mip);
                downsample_region(&prev[mip - 1], pw, ph, &mut rest[0], lw, lh, (rx0, ry0, rx1, ry1));
            }
            // Nur den geänderten Ausschnitt hochladen.
            let level = &tile.levels[mip];
            let offset = (ry0 * lw + rx0) as u64 * 4;
            self.queue.write_texture(
                wgpu::TexelCopyTextureInfo { texture: &tile.texture, mip_level: mip as u32, origin: wgpu::Origin3d { x: rx0, y: ry0, z: 0 }, aspect: wgpu::TextureAspect::All },
                level,
                wgpu::TexelCopyBufferLayout { offset, bytes_per_row: Some(lw * 4), rows_per_image: Some(lh) },
                wgpu::Extent3d { width: rx1 - rx0, height: ry1 - ry0, depth_or_array_layers: 1 },
            );
        }
    }
}

/// Wie [`downsample`], aber nur für den Bereich `r` (in Zielkoordinaten) und in ein bestehendes Ziel.
fn downsample_region(src: &[u8], w: u32, h: u32, dst: &mut [u8], nw: u32, _nh: u32, r: (u32, u32, u32, u32)) {
    let (w, h) = (w as usize, h as usize);
    for y in r.1 as usize..r.3 as usize {
        let (y0, y1) = ((y * 2).min(h - 1), (y * 2 + 1).min(h - 1));
        for x in r.0 as usize..r.2 as usize {
            let (x0, x1) = ((x * 2).min(w - 1), (x * 2 + 1).min(w - 1));
            for c in 0..4 {
                let s = u32::from(src[(y0 * w + x0) * 4 + c])
                    + u32::from(src[(y0 * w + x1) * 4 + c])
                    + u32::from(src[(y1 * w + x0) * 4 + c])
                    + u32::from(src[(y1 * w + x1) * 4 + c]);
                dst[(y * nw as usize + x) * 4 + c] = ((s + 2) / 4) as u8;
            }
        }
    }
}

/// Halbiert ein RGBA8-Bild per 2×2-Mittelwert.
fn downsample(src: &[u8], w: u32, h: u32, nw: u32, nh: u32) -> Vec<u8> {
    let (w, h) = (w as usize, h as usize);
    let mut out = vec![0u8; nw as usize * nh as usize * 4];
    for y in 0..nh as usize {
        let (y0, y1) = ((y * 2).min(h - 1), (y * 2 + 1).min(h - 1));
        for x in 0..nw as usize {
            let (x0, x1) = ((x * 2).min(w - 1), (x * 2 + 1).min(w - 1));
            for c in 0..4 {
                let s = u32::from(src[(y0 * w + x0) * 4 + c])
                    + u32::from(src[(y0 * w + x1) * 4 + c])
                    + u32::from(src[(y1 * w + x0) * 4 + c])
                    + u32::from(src[(y1 * w + x1) * 4 + c]);
                out[(y * nw as usize + x) * 4 + c] = ((s + 2) / 4) as u8;
            }
        }
    }
    out
}

static STATUS: Mutex<String> = Mutex::new(String::new());

/// Letzte Meldung des Renderers (GPU-Name oder Fehler), für die Anzeige in der App.
pub fn status() -> String {
    STATUS.lock().map(|s| s.clone()).unwrap_or_default()
}

fn log(msg: &str) {
    if let Ok(mut s) = STATUS.lock() {
        *s = msg.to_string();
    }
}
