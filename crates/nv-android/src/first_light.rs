//! The diagnostic colour screen the app shows when no game is installed.
//!
//! A window that clears to a colour that turns once a second, the adapter's name and Vulkan
//! version in logcat, and a frame count: proof on a new phone that the activity, winit's loop,
//! the surface and wgpu all work, with no game files and nothing of the port above the platform
//! layer involved.

use std::sync::Arc;
use std::time::Instant;

use winit::application::ApplicationHandler;
use winit::event::WindowEvent;
use winit::event_loop::{ActiveEventLoop, EventLoop};
use winit::platform::android::activity::AndroidApp;
use winit::platform::android::EventLoopBuilderExtAndroid;
use winit::window::{Window, WindowId};

use crate::logcat;

/// The activity's thread for as long as the activity is resumed: the loop winit's Android backend
/// runs on, and the colour screen in it.
pub(super) fn run(app: AndroidApp) {
    let mut builder = EventLoop::builder();
    // The AndroidApp is not global state: the loop it makes must be told which activity it serves.
    // It is also the loop's thread: `android_main`'s, the activity's.
    builder.with_android_app(app);
    let event_loop = match builder.build() {
        Ok(loop_) => loop_,
        Err(e) => {
            logcat::warn(&format!("nv-rs: no event loop on Android ({e})"));
            return;
        }
    };
    let mut first_light = FirstLight::default();
    if let Err(e) = event_loop.run_app(&mut first_light) {
        logcat::warn(&format!("nv-rs: the event loop ended ({e})"));
    }
    logcat::info("nv-rs: the event loop returned");
}

/// The test target's state: the window, and the surface drawn with.
#[derive(Default)]
struct FirstLight {
    window: Option<Arc<Window>>,
    gpu: Option<Gpu>,
    /// Frames shown, drawn and (every [`REPORT_EVERY`] of them) reported.
    frames: u64,
    /// When the frame count was last reported, for the frames per second in the next one.
    reported: Option<Instant>,
    /// Why a frame was not shown, said once per run: a surface lost on every frame must not fill
    /// logcat.
    said: bool,
    /// Surfaces made again after the swap chain's was lost.
    lost: u64,
}

/// How many frames go by between two logcat lines of the test target.
const REPORT_EVERY: u64 = 60;

/// The phone's Vulkan device and the swap chain on the window.
struct Gpu {
    instance: wgpu::Instance,
    surface: wgpu::Surface<'static>,
    device: wgpu::Device,
    queue: wgpu::Queue,
    config: wgpu::SurfaceConfiguration,
}

impl FirstLight {
    /// The window and the GPU, once the activity is resumed: the window is the activity's
    /// surface, which exists only while it is.
    fn wake(&mut self, event_loop: &ActiveEventLoop) {
        if self.window.is_some() {
            return;
        }
        let window =
            match event_loop.create_window(Window::default_attributes().with_title("nv-rs")) {
                Ok(w) => Arc::new(w),
                Err(e) => {
                    logcat::warn(&format!("nv-rs: no window on Android ({e})"));
                    event_loop.exit();
                    return;
                }
            };
        logcat::info(&format!(
            "nv-rs: window {:?}, scale {}, visible {}",
            window.inner_size(),
            window.scale_factor(),
            window.is_visible().unwrap_or(false)
        ));
        let gpu = Gpu::new(window.clone()).or_else(|reason| {
            #[cfg(target_arch = "aarch64")]
            if wgpu::hal::vulkan::android_driver::retry_with_stock(&reason) {
                return Gpu::new(window.clone());
            }
            Err(reason)
        });
        match gpu {
            Ok(gpu) => {
                logcat::info(&format!(
                    "nv-rs: swap chain {}x{} {:?} {:?}, latency {}",
                    gpu.config.width,
                    gpu.config.height,
                    gpu.config.format,
                    gpu.config.present_mode,
                    gpu.config.desired_maximum_frame_latency
                ));
                self.gpu = Some(gpu);
            }
            Err(e) => {
                logcat::warn(&format!("nv-rs: no GPU surface ({e})"));
                event_loop.exit();
            }
        }
        self.window = Some(window);
        self.reported = Some(Instant::now());
    }

    /// Clears the swap chain's next image to this frame's colour and shows it.
    fn draw(&mut self, window: &Arc<Window>) {
        let Some(gpu) = &mut self.gpu else {
            return;
        };
        let (width, height) = {
            let size = window.inner_size();
            (size.width.max(1), size.height.max(1))
        };
        if (gpu.config.width, gpu.config.height) != (width, height) {
            gpu.config.width = width;
            gpu.config.height = height;
            gpu.surface.configure(&gpu.device, &gpu.config);
            logcat::info(&format!("nv-rs: swap chain resized to {width}x{height}"));
        }
        let (image, again) = match gpu.surface.get_current_texture() {
            wgpu::CurrentSurfaceTexture::Success(image) => (image, false),
            wgpu::CurrentSurfaceTexture::Suboptimal(image) => (image, true),
            wgpu::CurrentSurfaceTexture::Outdated => {
                gpu.surface.configure(&gpu.device, &gpu.config);
                return;
            }
            wgpu::CurrentSurfaceTexture::Lost => {
                self.lost = self.lost.saturating_add(1);
                self.make_surface_again(window);
                return;
            }
            // Nothing to draw on right now: the loop asks again (see `resumed`/`suspended`).
            wgpu::CurrentSurfaceTexture::Timeout
            | wgpu::CurrentSurfaceTexture::Occluded
            | wgpu::CurrentSurfaceTexture::Validation => {
                if !self.said {
                    self.said = true;
                    logcat::warn("nv-rs: no frame shown (the surface is not ready)");
                }
                return;
            }
        };
        let view = image.texture.create_view(&Default::default());
        // A colour that turns once a second, so a screenshot and two frames a second apart say
        // the loop is running rather than showing one image it made once.
        let turn = (self.frames / 60) % 3;
        let clear = match turn {
            0 => wgpu::Color {
                r: 0.10,
                g: 0.20,
                b: 0.45,
                a: 1.0,
            },
            1 => wgpu::Color {
                r: 0.45,
                g: 0.20,
                b: 0.10,
                a: 1.0,
            },
            _ => wgpu::Color {
                r: 0.10,
                g: 0.45,
                b: 0.20,
                a: 1.0,
            },
        };
        let mut encoder = gpu.device.create_command_encoder(&Default::default());
        {
            let _pass = encoder.begin_render_pass(&wgpu::RenderPassDescriptor {
                label: Some("nv-rs: clear"),
                color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                    view: &view,
                    depth_slice: None,
                    resolve_target: None,
                    ops: wgpu::Operations {
                        load: wgpu::LoadOp::Clear(clear),
                        store: wgpu::StoreOp::Store,
                    },
                })],
                depth_stencil_attachment: None,
                timestamp_writes: None,
                occlusion_query_set: None,
                multiview_mask: None,
            });
        }
        gpu.queue.submit([encoder.finish()]);
        gpu.queue.present(image);
        if again {
            gpu.surface.configure(&gpu.device, &gpu.config);
        }
        self.frames += 1;
        self.count();
    }

    /// A lost swap chain (the driver said so): the surface is made again on the same window and
    /// configured afresh. The device and everything drawn with it stay.
    fn make_surface_again(&mut self, window: &Arc<Window>) {
        let Some(gpu) = &mut self.gpu else {
            return;
        };
        let surface = match gpu.instance.create_surface(window.clone()) {
            Ok(surface) => surface,
            Err(e) => {
                logcat::warn(&format!("nv-rs: no surface again ({e})"));
                return;
            }
        };
        surface.configure(&gpu.device, &gpu.config);
        gpu.surface = surface;
        logcat::info(&format!(
            "nv-rs: the swap chain was lost and is made again ({} lost)",
            self.lost
        ));
    }

    /// Says the frame count and the frames per second since the last line, every
    /// [`REPORT_EVERY`] frames.
    fn count(&mut self) {
        if self.frames % REPORT_EVERY != 0 {
            return;
        }
        let now = Instant::now();
        let (frames, seconds) = match self.reported.replace(now) {
            Some(last) => (REPORT_EVERY, now.duration_since(last).as_secs_f64()),
            // The first report has the ones before it (the window's first frames).
            None => (self.frames, 0.0),
        };
        let rate = if seconds > 0.0 {
            format!("{:.1} fps", frames as f64 / seconds)
        } else {
            "first line".into()
        };
        logcat::info(&format!(
            "nv-rs: {} frames shown, {}, {:?}",
            self.frames,
            rate,
            self.gpu.as_ref().map(|g| g.config.present_mode)
        ));
    }
}

impl Gpu {
    /// The phone's Vulkan adapter, its device, and the window's swap chain.
    fn new(window: Arc<Window>) -> Result<Gpu, String> {
        let instance = wgpu::Instance::new(wgpu::InstanceDescriptor {
            backends: wgpu::Backends::VULKAN,
            ..wgpu::InstanceDescriptor::new_without_display_handle()
        });
        let surface = instance
            .create_surface(window.clone())
            .map_err(|e| format!("the window's surface: {e}"))?;
        let adapter = block_on(instance.request_adapter(&wgpu::RequestAdapterOptions {
            power_preference: wgpu::PowerPreference::HighPerformance,
            force_fallback_adapter: false,
            compatible_surface: Some(&surface),
            apply_limit_buckets: false,
        }))
        .map_err(|e| format!("no adapter for the window: {e}"))?;
        let info = adapter.get_info();
        logcat::info(&format!(
            "nv-rs: adapter {:?} ({:?}, {:?}), driver {} {}",
            info.name, info.device_type, info.backend, info.driver, info.driver_info
        ));
        logcat::info(&format!(
            "nv-rs: limits max_texture_2d {} max_buffer {} max_bind_groups {}",
            adapter.limits().max_texture_dimension_2d,
            adapter.limits().max_buffer_size,
            adapter.limits().max_bind_groups
        ));
        let (device, queue) = block_on(adapter.request_device(&wgpu::DeviceDescriptor::default()))
            .map_err(|e| format!("no device on {:?}: {e}", info.name))?;
        device.on_uncaptured_error(Arc::new(|e| {
            logcat::warn(&format!("nv-rs: wgpu error: {e}"));
        }));
        let caps = surface.get_capabilities(&adapter);
        let format = caps
            .formats
            .iter()
            .copied()
            .find(wgpu::TextureFormat::is_srgb)
            .or_else(|| caps.formats.first().copied())
            .ok_or("the window's surface offers no format")?;
        let size = window.inner_size();
        let config = wgpu::SurfaceConfiguration {
            usage: wgpu::TextureUsages::RENDER_ATTACHMENT,
            format,
            width: size.width.max(1),
            height: size.height.max(1),
            present_mode: wgpu::PresentMode::Fifo,
            color_space: wgpu::SurfaceColorSpace::Auto,
            desired_maximum_frame_latency: 2,
            alpha_mode: caps
                .alpha_modes
                .first()
                .copied()
                .unwrap_or(wgpu::CompositeAlphaMode::Auto),
            view_formats: vec![],
        };
        surface.configure(&device, &config);
        Ok(Gpu {
            instance,
            surface,
            device,
            queue,
            config,
        })
    }
}

impl ApplicationHandler for FirstLight {
    fn resumed(&mut self, event_loop: &ActiveEventLoop) {
        engine_platform::d3d9real::hide_system_bars();
        self.wake(event_loop);
    }

    fn suspended(&mut self, _event_loop: &ActiveEventLoop) {
        // The activity's surface goes away with it, and so does the swap chain on it: the window
        // and the GPU are made again when the activity is resumed.
        logcat::info(&format!("nv-rs: suspended after {} frames", self.frames));
        self.gpu = None;
        self.window = None;
    }

    fn window_event(
        &mut self,
        event_loop: &ActiveEventLoop,
        _window: WindowId,
        event: WindowEvent,
    ) {
        match event {
            WindowEvent::CloseRequested | WindowEvent::Destroyed => event_loop.exit(),
            WindowEvent::Resized(size) => {
                logcat::info(&format!("nv-rs: window resized to {size:?}"));
                if let (Some(gpu), true) = (&mut self.gpu, size.width > 0 && size.height > 0) {
                    gpu.config.width = size.width;
                    gpu.config.height = size.height;
                    gpu.surface.configure(&gpu.device, &gpu.config);
                }
            }
            WindowEvent::RedrawRequested => {
                if let Some(window) = self.window.clone() {
                    self.draw(&window);
                    // The next frame: the loop rests until this window asks for one again.
                    window.request_redraw();
                }
            }
            _ => {}
        }
    }
}

/// Runs `f` to its end on this thread: wgpu's native futures are ready when polled, and the
/// waker only has to exist (`d3d9-wgpu`'s `device::block_on` is the same).
fn block_on<F: std::future::Future>(f: F) -> F::Output {
    struct Noop;
    impl std::task::Wake for Noop {
        fn wake(self: Arc<Self>) {}
    }
    let waker = std::task::Waker::from(Arc::new(Noop));
    let mut context = std::task::Context::from_waker(&waker);
    let mut f = std::pin::pin!(f);
    loop {
        if let std::task::Poll::Ready(value) = f.as_mut().poll(&mut context) {
            return value;
        }
        std::thread::yield_now();
    }
}
