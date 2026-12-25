//! Captures one named output of a wlroots compositor (Sway, Hyprland) with
//! `wlr-screencopy`.
//!
//! Why not the ScreenCast portal, which every other Wayland path here uses:
//! `xdg-desktop-portal-wlr` leaves the choice of output to the user's chooser
//! (or a static config), and `SelectSources` cannot name one, so a session could
//! end up showing the laptop's screen instead of the phone's new monitor. Here
//! the client names the output, no dialog appears, and `copy_with_damage` still
//! gives a frame only when something changed.

use crate::capture::scale::Scaler;
use crate::capture::{Frame, PixelFormat};
use crate::protocol::host_monotonic_us;
use std::os::fd::{AsFd, AsRawFd, FromRawFd, OwnedFd};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};
use wayland_client::globals::{registry_queue_init, GlobalList, GlobalListContents};
use wayland_client::protocol::{wl_buffer, wl_output, wl_registry, wl_shm, wl_shm_pool};
use wayland_client::{delegate_noop, Connection, Dispatch, EventQueue, Proxy, QueueHandle, WEnum};
use wayland_protocols_wlr::screencopy::v1::client::{
    zwlr_screencopy_frame_v1::{self as screencopy_frame, ZwlrScreencopyFrameV1},
    zwlr_screencopy_manager_v1::ZwlrScreencopyManagerV1,
};

/// The first `wl_output` version that carries the connector name.
const OUTPUT_NAME_VERSION: u32 = 4;
/// Copies that fail in a row before the capture gives up.
const MAX_FAILURES: u32 = 20;
/// How often a waiting capture thread looks at its stop flag.
const STOP_POLL_MS: i32 = 100;

/// What the current frame object has told us so far.
#[derive(Default)]
struct Pending {
    format: Option<(wl_shm::Format, u32, u32, u32)>,
    buffer_done: bool,
    y_invert: bool,
    ready: bool,
    failed: bool,
}

#[derive(Default)]
struct State {
    /// Each `wl_output` with its connector name once announced.
    outputs: Vec<(wl_output::WlOutput, Option<String>)>,
    pending: Pending,
}

struct Client {
    conn: Connection,
    queue: EventQueue<State>,
    state: State,
    shm: wl_shm::WlShm,
    manager: ZwlrScreencopyManagerV1,
}

impl Client {
    fn connect() -> Result<Self, String> {
        let conn = Connection::connect_to_env().map_err(|e| format!("cannot connect to the Wayland display: {e}"))?;
        let (globals, mut queue) =
            registry_queue_init::<State>(&conn).map_err(|e| format!("cannot list the Wayland globals: {e}"))?;
        let qh = queue.handle();
        let shm = globals.bind(&qh, 1..=1, ()).map_err(|e| format!("no wl_shm: {e}"))?;
        let manager = globals
            .bind(&qh, 1..=3, ())
            .map_err(|_| "the compositor does not offer wlr-screencopy".to_string())?;
        let mut state = State::default();
        bind_outputs(&globals, &qh, &mut state)?;
        queue.roundtrip(&mut state).map_err(|e| format!("Wayland: {e}"))?;
        Ok(Client { conn, queue, state, shm, manager })
    }

    fn output(&self, name: &str) -> Option<wl_output::WlOutput> {
        self.state.outputs.iter().find(|(_, n)| n.as_deref() == Some(name)).map(|(o, _)| o.clone())
    }

    /// Dispatches events until `done`, or `false` once `stop` is set.
    fn wait(&mut self, stop: &AtomicBool, done: impl Fn(&Pending) -> bool) -> Result<bool, String> {
        let err = |e: &dyn std::fmt::Display| format!("Wayland connection lost: {e}");
        loop {
            self.queue.dispatch_pending(&mut self.state).map_err(|e| err(&e))?;
            if done(&self.state.pending) {
                return Ok(true);
            }
            if stop.load(Ordering::Acquire) {
                return Ok(false);
            }
            self.conn.flush().map_err(|e| err(&e))?;
            // `None` means events are already queued; dispatch them first.
            let Some(guard) = self.queue.prepare_read() else { continue };
            let mut fd = libc::pollfd { fd: guard.connection_fd().as_raw_fd(), events: libc::POLLIN, revents: 0 };
            // Safety: one valid pollfd for the duration of the call.
            if unsafe { libc::poll(&mut fd, 1, STOP_POLL_MS) } > 0 {
                guard.read().map_err(|e| err(&e))?;
            }
        }
    }
}

fn bind_outputs(globals: &GlobalList, qh: &QueueHandle<State>, state: &mut State) -> Result<(), String> {
    let registry = globals.registry();
    for g in globals.contents().clone_list() {
        if g.interface == wl_output::WlOutput::interface().name {
            if g.version < OUTPUT_NAME_VERSION {
                return Err("the compositor is too old to name its outputs (wl_output 4)".into());
            }
            let output = registry.bind(g.name, OUTPUT_NAME_VERSION, qh, ());
            state.outputs.push((output, None));
        }
    }
    Ok(())
}

/// Whether this session can capture a named output; changes nothing.
pub fn probe() -> Result<(), String> {
    Client::connect().map(drop)
}

/// A shared-memory buffer the compositor copies into.
struct Buffer {
    buffer: wl_buffer::WlBuffer,
    map: *mut u8,
    len: usize,
    spec: (wl_shm::Format, u32, u32, u32),
}

impl Buffer {
    fn new(shm: &wl_shm::WlShm, qh: &QueueHandle<State>, spec: (wl_shm::Format, u32, u32, u32)) -> Result<Self, String> {
        let (format, width, height, stride) = spec;
        let len = stride as usize * height as usize;
        if len == 0 || len > i32::MAX as usize {
            return Err(format!("unusable buffer size {width}x{height} (stride {stride})"));
        }
        // Safety: a fresh memfd that this function owns, sized before mapping.
        let fd = unsafe {
            let fd = libc::memfd_create(c"displayswarm-screencopy".as_ptr(), libc::MFD_CLOEXEC);
            if fd < 0 {
                return Err(format!("memfd: {}", std::io::Error::last_os_error()));
            }
            OwnedFd::from_raw_fd(fd)
        };
        // Safety: the fd is valid; the mapping is checked and unmapped in drop.
        let map = unsafe {
            if libc::ftruncate(fd.as_raw_fd(), len as libc::off_t) < 0 {
                return Err(format!("ftruncate: {}", std::io::Error::last_os_error()));
            }
            libc::mmap(std::ptr::null_mut(), len, libc::PROT_READ, libc::MAP_SHARED, fd.as_raw_fd(), 0)
        };
        if map == libc::MAP_FAILED {
            return Err(format!("mmap: {}", std::io::Error::last_os_error()));
        }
        let pool = shm.create_pool(fd.as_fd(), len as i32, qh, ());
        let buffer = pool.create_buffer(0, width as i32, height as i32, stride as i32, format, qh, ());
        pool.destroy();
        Ok(Buffer { buffer, map: map as *mut u8, len, spec })
    }

    /// The picture, top row first.
    fn copy_out(&self, y_invert: bool) -> Vec<u8> {
        // Safety: the mapping is `len` bytes and the compositor is done with it
        // (the frame said `ready`).
        let pixels = unsafe { std::slice::from_raw_parts(self.map, self.len) };
        if y_invert {
            pixels.chunks_exact(self.spec.3 as usize).rev().flatten().copied().collect()
        } else {
            pixels.to_vec()
        }
    }
}

impl Drop for Buffer {
    fn drop(&mut self) {
        self.buffer.destroy();
        // Safety: the mapping made in `new`, not used after this.
        unsafe { libc::munmap(self.map as *mut libc::c_void, self.len) };
    }
}

fn pixel_format(format: wl_shm::Format) -> Option<PixelFormat> {
    match format {
        wl_shm::Format::Argb8888 | wl_shm::Format::Xrgb8888 => Some(PixelFormat::Bgra),
        wl_shm::Format::Abgr8888 | wl_shm::Format::Xbgr8888 => Some(PixelFormat::Rgba),
        _ => None,
    }
}

/// One captured picture at the output's own size.
#[derive(Debug, Clone)]
pub struct ShmFrame {
    pub data: Arc<Vec<u8>>,
    pub width: u32,
    pub height: u32,
    pub stride: usize,
    pub format: PixelFormat,
    pub timestamp_us: u64,
}

#[derive(Default)]
struct Slot {
    /// The newest frame not yet taken.
    frame: Option<ShmFrame>,
    error: Option<String>,
}

#[derive(Default)]
struct Shared {
    slot: Mutex<Slot>,
    changed: Condvar,
    stop: AtomicBool,
}

/// The capture thread for one output.
pub struct Screencopy {
    shared: Arc<Shared>,
    thread: Option<std::thread::JoinHandle<()>>,
}

impl Screencopy {
    /// Starts capturing the output called `name`.
    pub fn start(name: &str) -> Result<Self, String> {
        let mut client = Client::connect()?;
        // A just-created output can reach Wayland a moment after the IPC.
        let deadline = Instant::now() + Duration::from_secs(2);
        let output = loop {
            if let Some(output) = client.output(name) {
                break output;
            }
            if Instant::now() >= deadline {
                return Err(format!("the compositor offers no Wayland output called {name}"));
            }
            // Pick up outputs announced since the first look.
            client = Client::connect()?;
        };
        let shared = Arc::new(Shared::default());
        let theirs = shared.clone();
        let thread = std::thread::Builder::new()
            .name("displayswarm-screencopy".into())
            .spawn(move || {
                if let Err(e) = capture_loop(client, output, &theirs) {
                    log::error!("screencopy: {e}");
                    theirs.slot.lock().unwrap_or_else(|e| e.into_inner()).error = Some(e);
                    theirs.changed.notify_all();
                }
            })
            .map_err(|e| format!("could not spawn the screencopy thread: {e}"))?;
        Ok(Screencopy { shared, thread: Some(thread) })
    }

    /// Waits up to `timeout` for a frame newer than the last one taken. The
    /// error is why the capture stopped for good.
    pub fn next(&mut self, timeout: Duration) -> Result<Option<ShmFrame>, String> {
        let slot = self.shared.slot.lock().unwrap_or_else(|e| e.into_inner());
        let (mut slot, _) = self
            .shared
            .changed
            .wait_timeout_while(slot, timeout, |s| s.frame.is_none() && s.error.is_none())
            .unwrap_or_else(|e| e.into_inner());
        match slot.frame.take() {
            Some(frame) => Ok(Some(frame)),
            None => slot.error.clone().map_or(Ok(None), Err),
        }
    }

    fn error(&self) -> Option<String> {
        self.shared.slot.lock().unwrap_or_else(|e| e.into_inner()).error.clone()
    }
}

impl Drop for Screencopy {
    fn drop(&mut self) {
        self.shared.stop.store(true, Ordering::Release);
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
    }
}

fn capture_loop(mut client: Client, output: wl_output::WlOutput, shared: &Shared) -> Result<(), String> {
    let qh = client.queue.handle();
    let mut buffer: Option<Buffer> = None;
    let mut failures = 0;
    // The first copy is immediate; later ones wait for the output to change.
    let mut first = true;
    while !shared.stop.load(Ordering::Acquire) {
        client.state.pending = Pending::default();
        // 1: the cursor is part of the picture.
        let frame = client.manager.capture_output(1, &output, &qh, ());
        // Version 3 lists every buffer type, then says it is done.
        let v3 = frame.version() >= 3;
        if !client.wait(&shared.stop, |p| p.failed || if v3 { p.buffer_done } else { p.format.is_some() })? {
            break;
        }
        if let Some(spec) = client.state.pending.format.filter(|_| !client.state.pending.failed) {
            let Some(format) = pixel_format(spec.0) else {
                return Err(format!("unsupported screencopy pixel format {:?}", spec.0));
            };
            if buffer.as_ref().map(|b| b.spec) != Some(spec) {
                buffer = Some(Buffer::new(&client.shm, &qh, spec)?);
                first = true;
            }
            let buf = buffer.as_ref().expect("just made");
            if first || frame.version() < 2 {
                frame.copy(&buf.buffer);
            } else {
                frame.copy_with_damage(&buf.buffer);
            }
            if !client.wait(&shared.stop, |p| p.ready || p.failed)? {
                break;
            }
            if client.state.pending.ready {
                let timestamp_us = host_monotonic_us();
                let (_, width, height, stride) = spec;
                let data = Arc::new(buf.copy_out(client.state.pending.y_invert));
                let shm = ShmFrame { data, width, height, stride: stride as usize, format, timestamp_us };
                shared.slot.lock().unwrap_or_else(|e| e.into_inner()).frame = Some(shm);
                shared.changed.notify_all();
                first = false;
                failures = 0;
            }
        }
        frame.destroy();
        if client.state.pending.failed {
            failures += 1;
            if failures >= MAX_FAILURES {
                return Err("the compositor keeps refusing to copy the output (was it removed?)".into());
            }
            std::thread::sleep(Duration::from_millis(100));
        }
    }
    Ok(())
}

/// The capturer of a phone's headless output: screencopy, fitted to the
/// encoder's size.
pub struct WlrCapturer {
    // Field order: capture stops before the output is removed.
    capture: Screencopy,
    output: crate::display::wlroots::VirtualOutput,
    width: u32,
    height: u32,
    latest: Option<ShmFrame>,
    scaler: Scaler,
    live: bool,
    failure_reported: bool,
}

impl WlrCapturer {
    pub fn new(output: crate::display::wlroots::VirtualOutput, width: u32, height: u32) -> Result<Self, String> {
        let capture = Screencopy::start(output.name())?;
        Ok(WlrCapturer {
            capture,
            output,
            width,
            height,
            latest: None,
            scaler: Scaler::new(),
            live: false,
            failure_reported: false,
        })
    }

    pub fn has_real_frames(&self) -> bool {
        self.live
    }

    pub fn failure(&self) -> Option<String> {
        self.capture.error()
    }

    pub fn output_region(&self) -> crate::display::OutputRegion {
        self.output.region()
    }

    pub fn describe(&self) -> String {
        format!("wlr-screencopy of {}, scaled to {}x{}", self.output.name(), self.width, self.height)
    }

    fn render(&mut self, raw: &ShmFrame) -> Frame {
        let (w, h) = (self.width, self.height);
        let data = if (raw.width, raw.height) == (w, h) && raw.stride == w as usize * 4 {
            raw.data.to_vec()
        } else {
            let mut out = vec![0u8; w as usize * h as usize * 4];
            self.scaler.scale(&raw.data, raw.width, raw.height, raw.stride, &mut out, w, h);
            out
        };
        Frame { width: w, height: h, format: raw.format, data, timestamp_us: raw.timestamp_us, gpu: None }
    }

    /// A new frame within `timeout`, if the screen changed. A failure is an
    /// error once, then silence (the state says why).
    pub fn next_frame(&mut self, timeout: Duration) -> Result<Option<Frame>, Box<dyn std::error::Error + Send + Sync>> {
        match self.capture.next(timeout) {
            Ok(Some(raw)) => {
                self.live = true;
                let frame = self.render(&raw);
                self.latest = Some(raw);
                Ok(Some(frame))
            }
            Ok(None) => Ok(None),
            Err(e) if !self.failure_reported => {
                self.failure_reported = true;
                Err(e.into())
            }
            Err(_) => {
                std::thread::sleep(timeout);
                Ok(None)
            }
        }
    }

    /// The polling form: the last picture again when nothing changed, black
    /// before the first.
    pub fn capture_frame(&mut self) -> Result<Frame, Box<dyn std::error::Error + Send + Sync>> {
        if let Some(frame) = self.next_frame(Duration::from_millis(2))? {
            return Ok(frame);
        }
        match self.latest.clone() {
            Some(raw) => Ok(Frame { timestamp_us: host_monotonic_us(), ..self.render(&raw) }),
            None => {
                let black = [0, 0, 0, 0xff].repeat(self.width as usize * self.height as usize);
                Ok(Frame::new_rgba(self.width, self.height, black, host_monotonic_us()))
            }
        }
    }
}

impl Dispatch<wl_registry::WlRegistry, GlobalListContents> for State {
    fn event(
        _: &mut Self,
        _: &wl_registry::WlRegistry,
        _: wl_registry::Event,
        _: &GlobalListContents,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<wl_output::WlOutput, ()> for State {
    fn event(
        state: &mut Self,
        proxy: &wl_output::WlOutput,
        event: wl_output::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let wl_output::Event::Name { name } = event {
            if let Some(o) = state.outputs.iter_mut().find(|(o, _)| o == proxy) {
                o.1 = Some(name);
            }
        }
    }
}

impl Dispatch<ZwlrScreencopyFrameV1, ()> for State {
    fn event(
        state: &mut Self,
        _: &ZwlrScreencopyFrameV1,
        event: screencopy_frame::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        use screencopy_frame::Event;
        let pending = &mut state.pending;
        match event {
            Event::Buffer { format: WEnum::Value(format), width, height, stride } => {
                pending.format = Some((format, width, height, stride));
            }
            Event::BufferDone => pending.buffer_done = true,
            Event::Flags { flags: WEnum::Value(flags) } => {
                pending.y_invert = flags.contains(screencopy_frame::Flags::YInvert);
            }
            Event::Ready { .. } => pending.ready = true,
            Event::Failed => pending.failed = true,
            _ => {}
        }
    }
}

delegate_noop!(State: ignore wl_shm::WlShm);
delegate_noop!(State: ignore wl_shm_pool::WlShmPool);
delegate_noop!(State: ignore wl_buffer::WlBuffer);
delegate_noop!(State: ignore ZwlrScreencopyManagerV1);

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_32_bit_formats_are_taken_in_their_byte_order() {
        assert_eq!(pixel_format(wl_shm::Format::Xrgb8888), Some(PixelFormat::Bgra));
        assert_eq!(pixel_format(wl_shm::Format::Argb8888), Some(PixelFormat::Bgra));
        assert_eq!(pixel_format(wl_shm::Format::Xbgr8888), Some(PixelFormat::Rgba));
        assert_eq!(pixel_format(wl_shm::Format::Rgb565), None);
    }
}
