//! Frames straight from DisplaySwarm's own display driver: shared GPU textures
//! the driver copies each finished desktop frame into. No screen capture.

use super::windows::{RawFrame, RawSource};
use super::windows_dxgi::{create_device, read_texture, D3d};
use super::windows_vp::Nv12Reader;
use crate::display::virtual_monitor::idd_contract as wire;
use crate::display::virtual_monitor::MonitorPlace;
use crate::display::windows_idd::Driver;
use crate::display::OutputRegion;
use std::time::{Duration, Instant};
use windows::core::{Interface, HSTRING};
use windows::Win32::Foundation::{CloseHandle, ERROR_FILE_NOT_FOUND, ERROR_NOT_FOUND, HANDLE, LUID, S_OK};
use windows::Win32::Graphics::Direct3D11::{
    ID3D11Device1, ID3D11Texture2D, D3D11_BIND_RENDER_TARGET, D3D11_BIND_SHADER_RESOURCE, D3D11_TEXTURE2D_DESC, D3D11_USAGE_DEFAULT,
};
use windows::Win32::Graphics::Dxgi::{
    CreateDXGIFactory1, IDXGIAdapter, IDXGIFactory4, IDXGIKeyedMutex, DXGI_SHARED_RESOURCE_READ, DXGI_SHARED_RESOURCE_WRITE,
};
use windows::Win32::System::Threading::{OpenEventW, WaitForSingleObject, SYNCHRONIZATION_SYNCHRONIZE};

type BoxError = Box<dyn std::error::Error + Send + Sync>;

/// The driver is asked at least this often: new textures signal a new event.
const RECHECK: Duration = Duration::from_millis(50);
/// The driver holds a texture only while it queues a copy.
const LOCK_MS: u32 = 20;
/// Our own copies for the zero-copy path: more than the frames in flight (one
/// waiting, one being encoded, the last one kept for repeats).
const COPIES: usize = 5;

struct Event(HANDLE);

impl Drop for Event {
    fn drop(&mut self) {
        // SAFETY: our own handle, closed once.
        unsafe {
            let _ = CloseHandle(self.0);
        }
    }
}

thread_local! {
    /// The capture thread's GPU device, kept across display layout changes: a
    /// zero-copy encoder is bound to it and takes a second or more to reopen.
    static DEVICE: std::cell::RefCell<Option<((u32, i32), D3d)>> = const { std::cell::RefCell::new(None) };
}

/// This thread's device on the GPU `luid`, made on first use or after a loss.
fn device_on(gpu: &IDXGIAdapter, luid: LUID) -> Result<D3d, String> {
    let key = (luid.LowPart, luid.HighPart);
    let share = |d: &D3d| D3d { device: d.device.clone(), context: d.context.clone() };
    DEVICE.with_borrow_mut(|kept| {
        if let Some((k, d)) = kept {
            // SAFETY: a plain query on a live device.
            if *k == key && unsafe { d.device.GetDeviceRemovedReason() }.is_ok() {
                return Ok(share(d));
            }
        }
        let d = create_device(Some(gpu))?;
        let out = share(&d);
        *kept = Some((key, d));
        Ok(out)
    })
}

/// The textures of one generation, opened on their GPU.
struct Ring {
    generation: u32,
    d3d: D3d,
    textures: Vec<(ID3D11Texture2D, IDXGIKeyedMutex)>,
    ready: Event,
    reader: Option<Nv12Reader>,
    staging: Option<(ID3D11Texture2D, u32, u32)>,
    copies: Vec<ID3D11Texture2D>,
    next_copy: usize,
}

impl Ring {
    /// The shared texture `from` copied (on the GPU) into one of our own, so
    /// the driver gets its texture back at once.
    fn copy(&mut self, from: &ID3D11Texture2D, width: u32, height: u32) -> Result<RawFrame, String> {
        if self.copies.is_empty() {
            let mut desc = D3D11_TEXTURE2D_DESC::default();
            // SAFETY: plain COM calls on live objects.
            unsafe { from.GetDesc(&mut desc) };
            desc.Usage = D3D11_USAGE_DEFAULT;
            desc.BindFlags = (D3D11_BIND_SHADER_RESOURCE.0 | D3D11_BIND_RENDER_TARGET.0) as u32;
            desc.CPUAccessFlags = 0;
            desc.MiscFlags = 0;
            for _ in 0..COPIES {
                let mut t = None;
                unsafe { self.d3d.device.CreateTexture2D(&desc, None, Some(&mut t)) }.map_err(|e| format!("CreateTexture2D: {e}"))?;
                self.copies.push(t.ok_or("no texture")?);
            }
        }
        let texture = self.copies[self.next_copy % self.copies.len()].clone();
        self.next_copy = (self.next_copy + 1) % self.copies.len();
        // SAFETY: same size and format, both on this device.
        unsafe { self.d3d.context.CopyResource(&texture, from) };
        let gpu = super::GpuFrame { device: self.d3d.device.clone(), context: self.d3d.context.clone(), texture, width, height };
        Ok(RawFrame { width, height, data: Vec::new(), gpu: Some(std::sync::Arc::new(gpu)), nv12: false })
    }
}

pub struct IddSource {
    driver: Driver,
    monitor_id: u32,
    gdi_name: String,
    out: Option<(u32, u32)>,
    ring: Option<Ring>,
    sequence: u64,
    failed: Option<String>,
    counts: Counts,
    /// Hand frames on as GPU textures instead of reading them back.
    zero_copy: bool,
}

/// Where frames go missing, once a second in the debug log.
struct Counts {
    since: Instant,
    /// Frames the driver made, those taken from it, and those handed on.
    made: u64,
    taken: u64,
    given: u64,
}

impl Counts {
    fn new() -> Self {
        Counts { since: Instant::now(), made: 0, taken: 0, given: 0 }
    }

    fn report(&mut self, name: &str) {
        if self.since.elapsed() >= Duration::from_secs(1) {
            if self.made > 0 {
                log::debug!("{name}: driver made {} frames, took {}, passed on {} in {} ms", self.made, self.taken, self.given, self.since.elapsed().as_millis());
            }
            *self = Counts::new();
        }
    }
}

// Used from the capture thread only; the COM objects are agile.
unsafe impl Send for IddSource {}

impl IddSource {
    pub fn new(place: &MonitorPlace, monitor_id: u32) -> Result<Self, String> {
        let driver = Driver::open()?.ok_or("DisplaySwarm's display driver is gone")?;
        driver.frame(monitor_id).map_err(|e| format!("the driver has no monitor {monitor_id}: {e}"))?;
        Ok(Self { driver, monitor_id, gdi_name: place.gdi_name.clone(), out: None, ring: None, sequence: 0, failed: None, counts: Counts::new(), zero_copy: false })
    }

    fn open_ring(info: &wire::FrameInfo, out: Option<(u32, u32)>, zero_copy: bool) -> Result<Ring, String> {
        let luid = LUID { LowPart: info.render_luid_low, HighPart: info.render_luid_high };
        // SAFETY: plain COM calls; names are the driver's, handles are owned by the results.
        unsafe {
            let factory: IDXGIFactory4 = CreateDXGIFactory1().map_err(|e| format!("CreateDXGIFactory1: {e}"))?;
            let gpu: IDXGIAdapter = factory.EnumAdapterByLuid(luid).map_err(|e| format!("the driver's GPU: {e}"))?;
            let d3d = device_on(&gpu, luid)?;
            let device: ID3D11Device1 = d3d.device.cast().map_err(|e| format!("ID3D11Device1: {e}"))?;
            let name = |what: &str| HSTRING::from(format!(r"Global\DisplaySwarmIdd-{}-{what}", info.generation));
            let ready = Event(OpenEventW(SYNCHRONIZATION_SYNCHRONIZE, false, &name("ready")).map_err(|e| format!("the frame event: {e}"))?);
            let mut textures = Vec::new();
            for i in 0..wire::RING_LENGTH {
                let access = DXGI_SHARED_RESOURCE_READ.0 | DXGI_SHARED_RESOURCE_WRITE.0;
                let t: ID3D11Texture2D =
                    device.OpenSharedResourceByName(&name(&i.to_string()), access).map_err(|e| format!("shared frame {i}: {e}"))?;
                let lock = t.cast().map_err(|e| format!("IDXGIKeyedMutex: {e}"))?;
                textures.push((t, lock));
            }
            let reader = out.filter(|_| !zero_copy).and_then(|(w, h)| match Nv12Reader::probe(&d3d, w, h) {
                Ok(()) => Some(Nv12Reader::new(D3d { device: d3d.device.clone(), context: d3d.context.clone() }, w, h)),
                Err(e) => {
                    log::warn!("Display driver frames: GPU NV12 conversion unavailable ({e}); converting on the CPU");
                    None
                }
            });
            log::info!(
                "Reading frames from DisplaySwarm's display driver: {}x{}, {}",
                info.width,
                info.height,
                match (zero_copy, &reader) {
                    (true, _) => "kept on the GPU",
                    (false, Some(_)) => "NV12 on the GPU",
                    (false, None) => "BGRA on the CPU",
                }
            );
            Ok(Ring { generation: info.generation, d3d, textures, ready, reader, staging: None, copies: Vec::new(), next_copy: 0 })
        }
    }

    /// Takes the newest frame if there is one since the last call. A picture may
    /// come back at once (CPU path) or later from the reader.
    fn fetch(&mut self) -> Result<Option<RawFrame>, String> {
        let info = match self.driver.frame(self.monitor_id) {
            Ok(i) => i,
            Err(e) => {
                if e.code() == ERROR_NOT_FOUND.to_hresult() || e.code() == ERROR_FILE_NOT_FOUND.to_hresult() {
                    self.failed = Some("the driver removed the monitor".into());
                    return Ok(None);
                }
                return Err(format!("asking the display driver for a frame: {e}"));
            }
        };
        if info.generation == 0 {
            return Ok(None);
        }
        if self.ring.as_ref().map_or(true, |r| r.generation != info.generation) {
            self.ring = None;
            self.sequence = 0;
            self.ring = Some(Self::open_ring(&info, self.out, self.zero_copy)?);
        }
        if info.sequence == self.sequence {
            return Ok(None);
        }
        let ring = self.ring.as_mut().expect("just opened");
        let (texture, lock) = ring.textures.get(info.index as usize).cloned().ok_or("the driver named a frame that does not exist")?;
        // SAFETY: a texture is only read between AcquireSync and ReleaseSync.
        // Called through the vtable because a timeout is a success code.
        let got = unsafe { (Interface::vtable(&lock).AcquireSync)(lock.as_raw(), 0, LOCK_MS) };
        got.ok().map_err(|e| format!("locking a shared frame: {e}"))?;
        if got != S_OK {
            return Ok(None); // still being written: next round
        }
        self.counts.made += info.sequence.saturating_sub(self.sequence);
        self.counts.taken += 1;
        self.sequence = info.sequence;
        let mut picture = Ok(None);
        if self.zero_copy {
            picture = ring.copy(&texture, info.width, info.height).map(Some);
        } else if let Some(reader) = ring.reader.as_mut() {
            if let Err(e) = reader.submit(&texture, info.width, info.height) {
                log::warn!("Display driver frames: GPU NV12 conversion failed ({e}); reading BGRA");
                ring.reader = None;
            }
        }
        if !self.zero_copy && ring.reader.is_none() {
            picture = read_texture(&ring.d3d, &texture, &mut ring.staging, info.width, info.height).map(Some);
        }
        // SAFETY: we hold the lock. Releasing also submits the queued GPU work.
        unsafe { lock.ReleaseSync(0) }.map_err(|e| format!("unlocking a shared frame: {e}"))?;
        picture
    }
}

impl IddSource {
    fn wait_for_frame(&mut self, timeout: Duration) -> Result<Option<RawFrame>, BoxError> {
        let deadline = Instant::now() + timeout;
        loop {
            match self.fetch() {
                Ok(Some(f)) => return Ok(Some(f)),
                Ok(None) => {}
                Err(e) => {
                    // The textures may have been replaced meanwhile: open them again.
                    log::debug!("Display driver frames: {e}");
                    self.ring = None;
                    std::thread::sleep(timeout.min(RECHECK));
                }
            }
            if self.failed.is_some() {
                return Ok(None);
            }
            let reader = self.ring.as_mut().and_then(|r| r.reader.as_mut());
            let pending = match reader {
                Some(r) => {
                    // Only the newest finished picture: handing them out one per
                    // call would keep a queue, once formed, for as long as the
                    // screen keeps changing.
                    let mut newest = None;
                    while let Some(f) = r.poll().ok().flatten() {
                        newest = Some(f);
                    }
                    if newest.is_some() {
                        return Ok(newest);
                    }
                    r.has_pending()
                }
                None => false,
            };
            let left = deadline.saturating_duration_since(Instant::now());
            if left.is_zero() {
                return Ok(None);
            }
            let wait = if pending { Duration::from_millis(1) } else { left.min(RECHECK) };
            match &self.ring {
                // SAFETY: the event outlives the wait.
                Some(r) => unsafe {
                    WaitForSingleObject(r.ready.0, wait.as_millis().max(1) as u32);
                },
                None => std::thread::sleep(wait),
            }
        }
    }
}

impl RawSource for IddSource {
    fn next_raw(&mut self, timeout: Duration) -> Result<Option<RawFrame>, BoxError> {
        self.counts.report(&self.gdi_name);
        let frame = self.wait_for_frame(timeout)?;
        self.counts.given += frame.is_some() as u64;
        Ok(frame)
    }

    fn describe(&self) -> String {
        format!("{} (DisplaySwarm display driver)", self.gdi_name)
    }

    fn failure(&self) -> Option<String> {
        self.failed.clone()
    }

    fn region(&self) -> Option<OutputRegion> {
        super::windows::sys::monitor_named(&self.gdi_name).map(|m| m.region())
    }

    fn set_output_size(&mut self, width: u32, height: u32) {
        let off = std::env::var("DISPLAYSWARM_GPU_NV12").is_ok_and(|v| v == "0");
        self.out = (!off && width % 2 == 0 && height % 2 == 0).then_some((width, height));
        self.ring = None;
        self.sequence = 0;
    }

    fn set_gpu_frames(&mut self, on: bool) {
        if on != self.zero_copy {
            self.zero_copy = on;
            // Pictures still being read back would come out after newer ones.
            self.ring = None;
            self.sequence = 0;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::display::model::Mode;
    use crate::display::virtual_monitor::VirtualMonitorProvider;
    use windows::Win32::Foundation::POINT;
    use windows::Win32::UI::WindowsAndMessaging::{GetCursorPos, SetCursorPos};

    /// The columns of the picture's middle band that differ from `base`.
    fn changed_columns(base: &[u8], now: &[u8], w: usize, y: usize) -> Option<(usize, usize)> {
        let hit = |x: usize| (y..y + 24).any(|r| base[r * w + x].abs_diff(now[r * w + x]) > 24);
        Some(((0..w).find(|&x| hit(x))?, (0..w).rev().find(|&x| hit(x))?))
    }

    /// How long the mouse pointer takes from moving to arriving here. Adds a
    /// monitor and moves the real pointer for some seconds. Needs the driver.
    #[test]
    #[ignore]
    fn bench_pointer_latency() {
        let (w, h) = (1600u32, 720u32);
        let monitor = crate::display::windows_idd::IddProvider.add(Mode { width: w, height: h, refresh_mhz: 60_000 }).expect("monitor");
        let place = monitor.locate().expect("place");
        let mut src = IddSource::new(&place, place.driver_frames.unwrap()).expect("source");
        src.set_output_size(w, h);
        let mut home = POINT::default();
        unsafe { GetCursorPos(&mut home) }.unwrap();
        let go = |x: i32, y: i32| unsafe { SetCursorPos(place.region.x + x, place.region.y + y) }.unwrap();
        let y = 300;
        // The desktop without the pointer, once it is still.
        let _ = unsafe { SetCursorPos(100, 100) };
        let mut base = None;
        let end = Instant::now() + Duration::from_secs(4);
        while Instant::now() < end {
            if let Some(f) = src.next_raw(Duration::from_millis(100)).unwrap() {
                base = Some(f);
            }
        }
        let base = base.expect("a first frame");
        assert!(base.nv12, "needs the GPU path");
        let report = |what: &str, mut ms: Vec<f64>, missed: usize| {
            ms.sort_by(f64::total_cmp);
            let at = |q: usize| ms.get(ms.len().saturating_sub(1) * q / 100).copied().unwrap_or(f64::NAN);
            println!("{what}: median {:.0} ms, 95% {:.0} ms, worst {:.0} ms ({} samples, {missed} missed)", at(50), at(95), at(100), ms.len());
        };
        // Single moves on a still screen.
        let (mut ms, mut missed) = (Vec::new(), 0);
        for i in 0..20 {
            let x = 100 + (i * 7 % 20) * 70;
            go(x, y);
            let t = Instant::now();
            let seen = loop {
                if t.elapsed() > Duration::from_secs(1) {
                    break false;
                }
                if let Some(f) = src.next_raw(Duration::from_millis(100)).unwrap() {
                    if changed_columns(&base.data, &f.data, w as usize, y as usize).is_some_and(|c| c.0.abs_diff(x as usize) < 20) {
                        break true;
                    }
                }
            };
            if seen {
                ms.push(t.elapsed().as_secs_f64() * 1000.0)
            } else {
                missed += 1
            }
            std::thread::sleep(Duration::from_millis(150));
        }
        report("single moves", ms, missed);
        // Steady movement: where the pointer is in each picture tells its age.
        let start = Instant::now();
        let mover = std::thread::spawn({
            let (ox, oy) = (place.region.x, place.region.y);
            move || {
                let mut at = Vec::new();
                for x in (100..1450).step_by(3) {
                    let _ = unsafe { SetCursorPos(ox + x, oy + y) };
                    at.push((x as usize, start.elapsed()));
                    std::thread::sleep(Duration::from_millis(8));
                }
                at
            }
        });
        let mut seen = Vec::new();
        src.counts = Counts::new();
        src.counts.since += Duration::from_secs(60); // not reset meanwhile
        let counted = Instant::now();
        while !mover.is_finished() {
            if let Some(f) = src.next_raw(Duration::from_millis(50)).unwrap() {
                let now = start.elapsed();
                if let Some(c) = changed_columns(&base.data, &f.data, w as usize, y as usize) {
                    seen.push((c, now));
                }
            }
        }
        let moves = mover.join().unwrap();
        let secs = counted.elapsed().as_secs_f64();
        let c = &src.counts;
        println!("per second: driver made {:.0}, took {:.0}, passed on {:.0}", c.made as f64 / secs, c.taken as f64 / secs, c.given as f64 / secs);
        // The pointer is the right end of what changed: it moves right, and what
        // it passed over may still be fading out behind it.
        let mut ages = Vec::new();
        let mut last = Duration::ZERO;
        for ((left, right), now) in seen {
            let pointer = right.saturating_sub(16).max(left);
            let Some(moved) = moves.iter().rev().find(|m| m.0 <= pointer) else { continue };
            let age = now.saturating_sub(moved.1).as_secs_f64() * 1000.0;
            let gap = (now - last).as_millis();
            if age > 100.0 || gap > 100 {
                println!("  at {} ms: columns {left}-{right}, {age:.0} ms old, {gap} ms after the previous picture", now.as_millis());
            }
            last = now;
            ages.push(age);
        }
        report("steady movement", ages, 0);
        let _ = unsafe { SetCursorPos(home.x, home.y) };
    }

    /// This process's CPU time so far, in ms.
    fn cpu_ms() -> f64 {
        use windows::Win32::Foundation::FILETIME;
        use windows::Win32::System::Threading::{GetCurrentProcess, GetProcessTimes};
        let mut t = [FILETIME::default(); 4];
        let [a, b, k, u] = &mut t;
        unsafe { GetProcessTimes(GetCurrentProcess(), a, b, k, u) }.unwrap();
        [t[2], t[3]].iter().map(|f| ((f.dwHighDateTime as u64) << 32 | f.dwLowDateTime as u64) as f64 / 10_000.0).sum()
    }

    /// Driver to encoder at the tablet's size and quality: read back and
    /// uploaded again, against left on the GPU. Adds a monitor. Run it with a
    /// video playing. Needs the driver and Quick Sync.
    #[test]
    #[ignore]
    fn bench_readback_against_zero_copy() {
        use crate::capture::windows::WindowsCapturer;
        use crate::capture::ScreenCapturer;
        let _ = env_logger::builder().try_init();
        let (w, h) = (2000u32, 1200u32);
        let monitor = crate::display::windows_idd::IddProvider.add(Mode { width: w, height: h, refresh_mhz: 60_000 }).expect("monitor");
        std::thread::sleep(Duration::from_secs(1));
        let place = monitor.locate().expect("place");
        let _moving = crate::capture::windows_bench::Animation::start(place.region.x + 100, place.region.y + 100);
        for round in 0..6 {
            let zero_copy = round % 2 == 1;
            let mut src = IddSource::new(&place, place.driver_frames.unwrap()).expect("source");
            src.set_gpu_frames(zero_copy);
            let mut cap = WindowsCapturer::from_source(Box::new(src), w, h, None);
            let mut enc = crate::encoder::create_encoder(w, h, 90, 20_000, Some(16));
            let (tx, rx) = crossbeam_channel::bounded::<crate::capture::Frame>(1);
            let worker = std::thread::spawn(move || {
                let (mut start, mut cpu, mut warm) = (Instant::now(), 0.0, false);
                let (mut ms, mut age, mut bytes, mut on_gpu) = (Vec::new(), Vec::new(), 0usize, 0usize);
                let first = Instant::now();
                // To look at the pictures of both ways side by side.
                let mut dump = std::env::var("DISPLAYSWARM_DUMP_OUT").ok().map(|p| {
                    std::io::BufWriter::new(std::fs::File::create(format!("{p}-{}.h264", if zero_copy { "gpu" } else { "cpu" })).unwrap())
                });
                for f in rx {
                    if !warm && first.elapsed() > Duration::from_secs(4) {
                        (start, cpu, warm) = (Instant::now(), cpu_ms(), true);
                    }
                    let t = Instant::now();
                    let out = enc.encode(&f).expect("encode");
                    if let Some(d) = &mut dump {
                        out.iter().for_each(|p| std::io::Write::write_all(d, &p.data).unwrap());
                    }
                    if warm {
                        ms.push(t.elapsed().as_secs_f64() * 1000.0);
                        age.push((crate::protocol::host_monotonic_us().saturating_sub(f.timestamp_us)) as f64 / 1000.0);
                        bytes += out.iter().map(|p| p.data.len()).sum::<usize>();
                        on_gpu += f.gpu.is_some() as usize;
                    }
                }
                let secs = start.elapsed().as_secs_f64();
                ms.sort_by(f64::total_cmp);
                age.sort_by(f64::total_cmp);
                let n = ms.len().max(1);
                println!(
                    "{}: {:.1} fps ({on_gpu} of {n} on the GPU), encode {:.1} ms (95% {:.1}, worst {:.0}), captured to encoded {:.1} ms (95% {:.1}), CPU {:.0}% of a core, {:.0} kbps",
                    if zero_copy { "zero-copy" } else { "read back" },
                    n as f64 / secs, ms[n / 2], ms[n * 95 / 100], ms[n - 1], age[n / 2], age[n * 95 / 100],
                    (cpu_ms() - cpu) / secs / 10.0, bytes as f64 * 0.008 / secs
                );
            });
            let end = Instant::now() + Duration::from_secs(10);
            while Instant::now() < end {
                if let Ok(Some(f)) = cap.next_frame(Duration::from_millis(100)) {
                    let _ = tx.send(f);
                }
            }
            drop(tx);
            worker.join().unwrap();
        }
    }
}
