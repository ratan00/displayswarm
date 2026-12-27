//! Windows capture -> encode benchmark, no phone needed. It animates a window
//! on the primary monitor (a topmost window repainted every DWM frame, so the
//! desktop changes ~60 times a second), captures the monitor with
//! Windows.Graphics.Capture, fits it to a phone-sized picture and encodes it,
//! the same two threads and pacing as `server.rs` (capture_loop/encoder_loop).
//!
//!   cargo test --release --features encoders --lib windows_bench -- --ignored --nocapture
//!
//! Env: `BENCH_SECS` (default 5), `BENCH_W`/`BENCH_H` (default 1600x720),
//! `BENCH_FPS` (default 60), `BENCH_MONITOR` (e.g. `\\.\DISPLAY2`, default the
//! main one), `DISPLAYSWARM_ZEROCOPY=1` to also run the zero-copy path.

use super::windows::{RawSource, WindowsCapturer};
use super::windows_wgc::WgcSource;
use super::{ScreenCapturer, PixelFormat};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};
use windows::core::w;
use windows::Win32::Foundation::{COLORREF, HWND, RECT};
use windows::Win32::Graphics::Dwm::DwmFlush;
use windows::Win32::Graphics::Gdi::{CreateSolidBrush, DeleteObject, FillRect, GetDC, ReleaseDC};
use windows::Win32::UI::WindowsAndMessaging::{
    CreateWindowExW, DestroyWindow, ShowWindow, SW_SHOWNOACTIVATE, WS_EX_NOACTIVATE, WS_EX_TOPMOST, WS_POPUP, WS_VISIBLE,
};

fn env_u32(k: &str, d: u32) -> u32 {
    std::env::var(k).ok().and_then(|v| v.parse().ok()).unwrap_or(d)
}

/// A window that changes every compositor frame until dropped.
pub(crate) struct Animation {
    stop: Arc<AtomicBool>,
    thread: Option<std::thread::JoinHandle<()>>,
}

impl Animation {
    pub(crate) fn start(left: i32, top: i32) -> Self {
        let stop = Arc::new(AtomicBool::new(false));
        let s2 = stop.clone();
        // A zero-distance mouse move wakes a sleeping display.
        unsafe {
            use windows::Win32::UI::Input::KeyboardAndMouse::{SendInput, INPUT, INPUT_0, INPUT_MOUSE, MOUSEEVENTF_MOVE, MOUSEINPUT};
            let mi = INPUT { r#type: INPUT_MOUSE, Anonymous: INPUT_0 { mi: MOUSEINPUT { dwFlags: MOUSEEVENTF_MOVE, ..Default::default() } } };
            SendInput(&[mi], std::mem::size_of::<INPUT>() as i32);
        }
        let thread = std::thread::spawn(move || unsafe {
            let hwnd: HWND = CreateWindowExW(
                WS_EX_TOPMOST | WS_EX_NOACTIVATE,
                w!("STATIC"),
                w!("displayswarm bench"),
                WS_POPUP | WS_VISIBLE,
                left,
                top,
                1280,
                720,
                None,
                None,
                None,
                None,
            )
            .unwrap_or_default();
            let _ = ShowWindow(hwnd, SW_SHOWNOACTIVATE);
            let dc = GetDC(hwnd);
            let mut t = 0u32;
            while !s2.load(Ordering::Relaxed) {
                for i in 0..48u32 {
                    let c = (i * 37 + t * 11) & 0xff;
                    let brush = CreateSolidBrush(COLORREF(c | ((255 - c) << 8) | (((i * 53 + t * 7) & 0xff) << 16)));
                    let x = ((i * 97 + t * 13) % 1200) as i32;
                    let y = ((i * 61 + t * 5) % 650) as i32;
                    let r = RECT { left: x, top: y, right: x + 80, bottom: y + 70 };
                    FillRect(dc, &r, brush);
                    let _ = DeleteObject(brush);
                }
                t = t.wrapping_add(1);
                let _ = DwmFlush();
            }
            ReleaseDC(hwnd, dc);
            let _ = DestroyWindow(hwnd);
        });
        std::thread::sleep(Duration::from_millis(500));
        Animation { stop, thread: Some(thread) }
    }
}

impl Drop for Animation {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

#[derive(Default)]
struct Stats {
    captured: AtomicU64,
    cap_us: AtomicU64,
    encoded: AtomicU64,
    enc_us: AtomicU64,
    enc_max_us: AtomicU64,
    bytes: AtomicU64,
}

/// One run of the server's two-stage pipeline for `secs` seconds.
fn run(label: &str, gpu: bool, secs: u64, w: u32, h: u32, fps: u32) {
    crate::capture::set_gpu_frames(false);
    let mut encoder = crate::encoder::create_encoder(w, h, fps, 12_000, None);
    // The encoder turns zero-copy on when it can; the CPU run forces it off.
    if !gpu {
        crate::capture::set_gpu_frames(false);
    }
    let backend = encoder.backend_name();
    let want = std::env::var("BENCH_MONITOR").ok();
    let mon = super::windows::sys::find_monitor(want.as_deref()).expect("no monitor");
    let (adapter, _) = super::windows_dxgi::pick_adapter(Some(&mon.name));
    let owner = super::windows_dxgi::adapter_for_output(&mon.name);
    let name = |a: Option<windows::Win32::Graphics::Dxgi::IDXGIAdapter>| {
        a.and_then(|a| unsafe { a.GetDesc() }.ok())
            .map(|d| String::from_utf16_lossy(&d.Description).trim_end_matches('\0').to_string())
            .unwrap_or_else(|| "default".into())
    };
    println!("[{label}] monitor {} owned by {}, captured on {}", mon.name, name(owner), name(adapter));
    let source = WgcSource::for_monitor(&mon).expect("WGC");
    let readback = source.readback_stats();
    let mut capturer = WindowsCapturer::from_source(Box::new(source), w, h, None);

    let slot: Arc<(Mutex<Option<crate::capture::Frame>>, Condvar)> = Arc::new((Mutex::new(None), Condvar::new()));
    let stats = Arc::new(Stats::default());
    let run = Arc::new(AtomicBool::new(true));

    let cap = {
        let (slot, stats, run) = (slot.clone(), stats.clone(), run.clone());
        std::thread::spawn(move || {
            let interval = Duration::from_micros(900_000 / fps as u64);
            let mut next_allowed = Instant::now();
            while run.load(Ordering::Relaxed) {
                let now = Instant::now();
                if now < next_allowed {
                    std::thread::sleep((next_allowed - now).min(Duration::from_millis(10)));
                    continue;
                }
                let t = Instant::now();
                if let Ok(Some(f)) = capturer.next_frame(Duration::from_millis(100)) {
                    stats.cap_us.fetch_add(t.elapsed().as_micros() as u64, Ordering::Relaxed);
                    stats.captured.fetch_add(1, Ordering::Relaxed);
                    *slot.0.lock().unwrap() = Some(f);
                    slot.1.notify_one();
                    let done = Instant::now();
                    next_allowed = (next_allowed + interval).max(done.checked_sub(interval).unwrap_or(done));
                }
            }
        })
    };
    let enc = {
        let (slot, stats, run) = (slot.clone(), stats.clone(), run.clone());
        std::thread::spawn(move || {
            while run.load(Ordering::Relaxed) {
                let frame = {
                    let mut g = slot.0.lock().unwrap();
                    if g.is_none() {
                        g = slot.1.wait_timeout(g, Duration::from_millis(100)).unwrap().0;
                    }
                    g.take()
                };
                let Some(frame) = frame else { continue };
                let t = Instant::now();
                let packets = encoder.encode(&frame).expect("encode");
                let us = t.elapsed().as_micros() as u64;
                if packets.is_empty() {
                    continue;
                }
                stats.enc_us.fetch_add(us, Ordering::Relaxed);
                stats.enc_max_us.fetch_max(us, Ordering::Relaxed);
                stats.encoded.fetch_add(1, Ordering::Relaxed);
                stats.bytes.fetch_add(packets.iter().map(|p| p.data.len() as u64).sum(), Ordering::Relaxed);
            }
        })
    };
    // Warm-up second, then measure.
    std::thread::sleep(Duration::from_secs(1));
    let (c0, e0, b0) = (stats.captured.load(Ordering::Relaxed), stats.encoded.load(Ordering::Relaxed), stats.bytes.load(Ordering::Relaxed));
    let (cu0, eu0) = (stats.cap_us.load(Ordering::Relaxed), stats.enc_us.load(Ordering::Relaxed));
    let (rb0, rn0) = readback.get();
    let t0 = Instant::now();
    std::thread::sleep(Duration::from_secs(secs));
    let dt = t0.elapsed().as_secs_f64();
    let (c1, e1, b1) = (stats.captured.load(Ordering::Relaxed), stats.encoded.load(Ordering::Relaxed), stats.bytes.load(Ordering::Relaxed));
    let (cu1, eu1) = (stats.cap_us.load(Ordering::Relaxed), stats.enc_us.load(Ordering::Relaxed));
    let (rb1, rn1) = readback.get();
    run.store(false, Ordering::Relaxed);
    let _ = (cap.join(), enc.join());
    let (cn, en) = ((c1 - c0).max(1) as f64, (e1 - e0).max(1) as f64);
    println!(
        "[{label}] {backend}, {w}x{h}: captured {:.1} fps, encoded {:.1} fps, {:.0} kbps\n    \
         capture call avg {:.2} ms (of which GPU copy/readback {:.2} ms; the rest is waiting for the next frame + scale)\n    \
         encode call avg {:.2} ms (max {:.2} ms)",
        cn / dt,
        en / dt,
        (b1 - b0) as f64 * 8.0 / 1000.0 / dt,
        (cu1 - cu0) as f64 / cn / 1000.0,
        (rb1 - rb0) as f64 / (rn1 - rn0).max(1) as f64 / 1000.0,
        (eu1 - eu0) as f64 / en / 1000.0,
        stats.enc_max_us.load(Ordering::Relaxed) as f64 / 1000.0,
    );
}

#[test]
#[ignore = "needs a desktop session and a GPU; run by hand"]
fn capture_to_encode_cpu_vs_zero_copy() {
    let (secs, w, h, fps) = (env_u32("BENCH_SECS", 5) as u64, env_u32("BENCH_W", 1600), env_u32("BENCH_H", 720), env_u32("BENCH_FPS", 60));
    let _ = env_logger::builder().filter_level(log::LevelFilter::Info).try_init();
    let want = std::env::var("BENCH_MONITOR").ok();
    let at = super::windows::sys::find_monitor(want.as_deref()).map(|m| (m.rect.left, m.rect.top)).unwrap_or((0, 0));
    let _anim = Animation::start(at.0, at.1);
    let _ = (PixelFormat::Bgra, <WgcSource as RawSource>::describe);
    run("CPU readback + SIMD scale/convert", false, secs, w, h, fps);
    if std::env::var("DISPLAYSWARM_ZEROCOPY").map(|v| v == "1").unwrap_or(false) {
        run("zero-copy (D3D11 video processor -> QSV)", true, secs, w, h, fps);
    }
}

/// The compositor's frame rate over `secs` seconds: (fps, 95th percentile and
/// longest gap in ms).
fn desktop_smoothness(secs: f64) -> (f64, f64, f64) {
    let start = Instant::now();
    let mut last = Instant::now();
    let mut gaps = Vec::new();
    while start.elapsed().as_secs_f64() < secs {
        unsafe {
            let _ = DwmFlush();
        }
        gaps.push(last.elapsed().as_secs_f64() * 1000.0);
        last = Instant::now();
    }
    let n = gaps.len();
    gaps.sort_by(f64::total_cmp);
    (n as f64 / start.elapsed().as_secs_f64(), gaps[n * 95 / 100], gaps[n - 1])
}

/// What each step of the capture path does to the desktop's own frame rate, on
/// `BENCH_MONITOR`. Play a video on the main screen while it runs. `BENCH_ROUNDS`
/// (default 2) rounds of 3 s per step.
#[test]
#[ignore = "needs a desktop session and a GPU; run by hand"]
fn desktop_smoothness_by_step() {
    use super::windows_dxgi::DxgiSource;
    let want = std::env::var("BENCH_MONITOR").ok();
    let mon = super::windows::sys::find_monitor(want.as_deref()).expect("no monitor");
    let (w, h) = (mon.region().width as u32, mon.region().height as u32);
    let steps = ["nothing", "session only", "take frames", "+ NV12 copy", "+ encode", "+ region", "duplication", "nothing"];
    for round in 1..=env_u32("BENCH_ROUNDS", 2) {
        for step in steps {
            let run = Arc::new(AtomicBool::new(true));
            let frames = Arc::new(AtomicU64::new(0));
            let worker = (step != "nothing").then(|| {
                let (run, frames, name) = (run.clone(), frames.clone(), mon.name.clone());
                std::thread::spawn(move || {
                    let tick = Duration::from_millis(100);
                    if step == "duplication" {
                        let mut src = match DxgiSource::new(&name) {
                            Ok(s) => s,
                            Err(e) => return println!("  duplication unavailable: {e}"),
                        };
                        while run.load(Ordering::Relaxed) {
                            if matches!(src.next_raw(tick), Ok(Some(_))) {
                                frames.fetch_add(1, Ordering::Relaxed);
                            }
                        }
                        return;
                    }
                    let mon = super::windows::sys::monitor_named(&name).expect("no monitor");
                    let mut src = WgcSource::for_monitor(&mon).expect("WGC");
                    if step == "session only" || step == "take frames" {
                        while run.load(Ordering::Relaxed) {
                            if step == "session only" {
                                std::thread::sleep(tick);
                            } else if src.discard_frames(tick) {
                                frames.fetch_add(1, Ordering::Relaxed);
                            }
                        }
                        return;
                    }
                    let mut encoder = (step != "+ NV12 copy")
                        .then(|| crate::encoder::ffmpeg::FfmpegEncoder::try_new("h264_qsv", w, h, 90, 20_000, Some(16)).expect("encoder"));
                    let mut cap = WindowsCapturer::from_source(Box::new(src), w, h, None);
                    while run.load(Ordering::Relaxed) {
                        let frame = cap.next_frame(tick);
                        if step == "+ region" {
                            let _ = cap.output_region();
                        }
                        if let Ok(Some(f)) = frame {
                            frames.fetch_add(1, Ordering::Relaxed);
                            if let Some(e) = encoder.as_mut() {
                                use crate::encoder::VideoEncoder;
                                let _ = e.encode(&f).expect("encode");
                            }
                        }
                    }
                })
            });
            std::thread::sleep(Duration::from_millis(1800));
            let before = frames.load(Ordering::Relaxed);
            let (fps, p95, worst) = desktop_smoothness(3.0);
            let got = frames.load(Ordering::Relaxed) - before;
            run.store(false, Ordering::Relaxed);
            if let Some(t) = worker {
                let _ = t.join();
            }
            println!("round {round} {step:<13}: desktop {fps:>5.1} fps, 95% {p95:>4.0} ms, worst {worst:>4.0} ms | captured {:.0} fps", got as f64 / 3.0);
        }
    }
}
