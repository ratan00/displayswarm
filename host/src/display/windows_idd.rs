//! DisplaySwarm's own display driver (`driver/idd`): adds and removes a monitor
//! per session without ever reloading the driver, and hands out its frames as
//! shared GPU textures ([`crate::capture::windows_idd`]), so the desktop is not
//! captured. The wire format is [`super::virtual_monitor::idd_contract`].

use super::model::{Availability, Mode};
use super::virtual_monitor::idd_contract as wire;
use super::virtual_monitor::{mode_label, MonitorPlace, ProviderKind, VirtualMonitor, VirtualMonitorProvider, NOT_INSTALLED_PREFIX};
use super::windows_vdd::VddSystem;
use super::windows_vdd_sys::{attach_monitor, extend_duplicated_desktop, monitor_place, WinVdd};
use super::DisplayError;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::mpsc::{channel, RecvTimeoutError, Sender};
use std::sync::Mutex;
use std::time::{Duration, Instant};
use windows::core::{GUID, PCWSTR};
use windows::Win32::Devices::DeviceAndDriverInstallation::{
    CM_Get_Device_Interface_ListW, CM_Get_Device_Interface_List_SizeW, CM_GET_DEVICE_INTERFACE_LIST_PRESENT, CR_SUCCESS,
};
use windows::Win32::Foundation::{CloseHandle, GENERIC_READ, GENERIC_WRITE, HANDLE, LUID};
use windows::Win32::Storage::FileSystem::{CreateFileW, FILE_FLAGS_AND_ATTRIBUTES, FILE_SHARE_READ, FILE_SHARE_WRITE, OPEN_EXISTING};
use windows::Win32::System::IO::DeviceIoControl;

/// `DISPLAYSWARM_OWN_DRIVER=0` goes back to the Virtual Display Driver.
pub const OWN_DRIVER_ENV: &str = "DISPLAYSWARM_OWN_DRIVER";
const APPEAR_TIMEOUT: Duration = Duration::from_secs(10);
/// Windows normally extends onto a new monitor by itself; after this it is attached.
const ATTACH_AFTER: Duration = Duration::from_millis(1500);
/// The driver unplugs its monitors after 10 s without a request.
const KEEP_ALIVE: Duration = Duration::from_secs(2);

/// An open handle to the driver.
pub struct Driver(HANDLE);

// A file handle; the driver serialises requests itself.
unsafe impl Send for Driver {}

impl Drop for Driver {
    fn drop(&mut self) {
        // SAFETY: our own handle, closed once.
        unsafe {
            let _ = CloseHandle(self.0);
        }
    }
}

fn interface_path() -> Option<Vec<u16>> {
    let (a, b, c, d) = wire::INTERFACE_GUID;
    let guid = GUID::from_values(a, b, c, d);
    let mut len = 0u32;
    // SAFETY: the list is written into a buffer of the length passed.
    unsafe {
        if CM_Get_Device_Interface_List_SizeW(&mut len, &guid, PCWSTR::null(), CM_GET_DEVICE_INTERFACE_LIST_PRESENT) != CR_SUCCESS {
            return None;
        }
        let mut buf = vec![0u16; len as usize];
        if CM_Get_Device_Interface_ListW(&guid, PCWSTR::null(), &mut buf, CM_GET_DEVICE_INTERFACE_LIST_PRESENT) != CR_SUCCESS {
            return None;
        }
        // A list of strings; the first is ours.
        let end = buf.iter().position(|&c| c == 0).filter(|&e| e > 0)?;
        buf.truncate(end + 1);
        Some(buf)
    }
}

impl Driver {
    /// `Ok(None)`: not installed.
    pub fn open() -> Result<Option<Self>, String> {
        let Some(path) = interface_path() else { return Ok(None) };
        // SAFETY: `path` is NUL-terminated and outlives the call.
        unsafe {
            CreateFileW(
                PCWSTR(path.as_ptr()),
                (GENERIC_READ | GENERIC_WRITE).0,
                FILE_SHARE_READ | FILE_SHARE_WRITE,
                None,
                OPEN_EXISTING,
                FILE_FLAGS_AND_ATTRIBUTES(0),
                HANDLE::default(),
            )
        }
        .map(|h| Some(Driver(h)))
        .map_err(|e| format!("opening DisplaySwarm's display driver: {e}"))
    }

    fn call<I: Copy, O: Copy>(&self, code: u32, input: Option<&I>, output: Option<&mut O>) -> windows::core::Result<()> {
        let mut got = 0u32;
        let out_len = output.as_ref().map_or(0, |_| std::mem::size_of::<O>() as u32);
        // SAFETY: both are plain `repr(C)` structs of the sizes passed.
        unsafe {
            DeviceIoControl(
                self.0,
                code,
                input.map(|i| i as *const I as *const _),
                input.map_or(0, |_| std::mem::size_of::<I>() as u32),
                output.map(|o| o as *mut O as *mut _),
                out_len,
                Some(&mut got),
                None,
            )?;
        }
        if got == out_len {
            Ok(())
        } else {
            Err(windows::Win32::Foundation::ERROR_INVALID_DATA.into())
        }
    }

    pub fn info(&self) -> windows::core::Result<wire::DriverInfo> {
        let mut out = wire::DriverInfo::default();
        self.call(wire::IOCTL_GET_INFO, None::<&u32>, Some(&mut out))?;
        Ok(out)
    }

    pub fn frame(&self, monitor_id: u32) -> windows::core::Result<wire::FrameInfo> {
        let mut out = wire::FrameInfo::default();
        self.call(wire::IOCTL_GET_FRAME, Some(&wire::MonitorRef::new(monitor_id)), Some(&mut out))?;
        Ok(out)
    }

    fn add(&self, mode: Mode, owner: u64) -> windows::core::Result<wire::MonitorReply> {
        let mut out = wire::MonitorReply::default();
        self.call(wire::IOCTL_ADD_MONITOR, Some(&wire::AddMonitor::new(mode.width, mode.height, mode.refresh_mhz, owner)), Some(&mut out))?;
        Ok(out)
    }

    fn remove(&self, monitor_id: u32) -> windows::core::Result<()> {
        self.call(wire::IOCTL_REMOVE_MONITOR, Some(&wire::MonitorRef::new(monitor_id)), None::<&mut u32>)
    }

    fn set_render_adapter(&self, luid: LUID) -> windows::core::Result<()> {
        self.call(wire::IOCTL_SET_RENDER_ADAPTER, Some(&wire::SetRenderAdapter::new(luid.LowPart, luid.HighPart)), None::<&mut u32>)
    }
}

/// Owner tags in use, one bit each. They are few and reused, so a restarted
/// host replaces the monitors its last run left, and Windows recognises the
/// monitor and remembers where the user put it.
static OWNERS: AtomicU32 = AtomicU32::new(0);
const OWNER_BASE: u64 = 0x6473_776d_0000_0000;

struct Owner(u32);

impl Owner {
    fn take() -> Option<Self> {
        (0..wire::MAX_MONITORS).find(|i| OWNERS.fetch_or(1 << i, Ordering::SeqCst) & (1 << i) == 0).map(Owner)
    }
    fn tag(&self) -> u64 {
        OWNER_BASE | self.0 as u64
    }
}

impl Drop for Owner {
    fn drop(&mut self) {
        OWNERS.fetch_and(!(1 << self.0), Ordering::SeqCst);
    }
}

/// When one of our monitors last came or went. Windows then rearranges the
/// desktop from its memory of similar layouts, and gives the other monitors
/// modes they had at some other time.
static LAST_CHANGE: Mutex<Option<Instant>> = Mutex::new(None);
/// A mode that differs within this time of a change is Windows' doing and is put
/// back; later it is the user's choice.
const REARRANGE_TIME: Duration = Duration::from_secs(10);
const MODE_RETRY: Duration = Duration::from_secs(1);

fn layout_changed() {
    *LAST_CHANGE.lock().unwrap_or_else(|e| e.into_inner()) = Some(Instant::now());
}

/// Whether to put a monitor's mode back now.
fn should_restore(wrong: bool, since_change: Option<Duration>, since_try: Option<Duration>) -> bool {
    wrong && since_change.is_some_and(|t| t < REARRANGE_TIME) && since_try.map_or(true, |t| t >= MODE_RETRY)
}

fn err(detail: impl std::fmt::Display) -> DisplayError {
    DisplayError::Io { context: "add a virtual monitor".into(), detail: detail.to_string() }
}

pub struct IddProvider;

impl VirtualMonitorProvider for IddProvider {
    fn kind(&self) -> ProviderKind {
        ProviderKind::OwnIdd
    }

    fn availability(&self) -> Availability {
        if std::env::var(OWN_DRIVER_ENV).is_ok_and(|v| v == "0") {
            return Availability::No(format!("{NOT_INSTALLED_PREFIX}DisplaySwarm's own display driver is turned off ({OWN_DRIVER_ENV}=0)."));
        }
        let driver = match Driver::open() {
            Ok(Some(d)) => d,
            Ok(None) => return Availability::No(format!("{NOT_INSTALLED_PREFIX}DisplaySwarm's own display driver.")),
            Err(e) => return Availability::No(e),
        };
        match driver.info() {
            Ok(i) if i.version == wire::PROTOCOL_VERSION => Availability::Yes,
            Ok(i) => Availability::No(format!(
                "DisplaySwarm's display driver speaks version {}, this app needs {}. Install the matching driver.",
                i.version,
                wire::PROTOCOL_VERSION
            )),
            Err(e) => Availability::No(format!("DisplaySwarm's display driver does not answer: {e}")),
        }
    }

    fn add(&self, mode: Mode) -> Result<Box<dyn VirtualMonitor>, DisplayError> {
        self.add_cancellable(mode, &AtomicBool::new(false))
    }

    fn add_cancellable(&self, mode: Mode, cancel: &AtomicBool) -> Result<Box<dyn VirtualMonitor>, DisplayError> {
        let driver = Driver::open().map_err(err)?.ok_or_else(|| err("DisplaySwarm's display driver is not installed"))?;
        // Windows should draw the monitor on the GPU that encodes it.
        let (gpu, why) = crate::capture::windows_dxgi::pick_adapter(None);
        if let Some(desc) = gpu.and_then(|g| unsafe { g.GetDesc() }.ok()) {
            if let Err(e) = driver.set_render_adapter(desc.AdapterLuid) {
                log::warn!("Could not choose the GPU for the virtual monitor ({why}): {e}");
            }
        }
        let owner = Owner::take().ok_or_else(|| err("all virtual monitors are in use"))?;
        let reply = driver.add(mode, owner.tag()).map_err(err)?;
        // From here on dropping `monitor` unplugs it again.
        let monitor = IddMonitor::new(driver, reply, mode, owner);
        let start = Instant::now();
        let mut attached = false;
        loop {
            if cancel.load(Ordering::SeqCst) {
                return Err(err("cancelled: the device left"));
            }
            if let Some(place) = monitor.locate() {
                if (place.region.width, place.region.height) == (mode.width, mode.height) {
                    log::info!("{} is {}", monitor.describe(), place.gdi_name);
                    return Ok(Box::new(monitor));
                }
            } else if !attached && start.elapsed() >= ATTACH_AFTER {
                attached = true;
                let done = match extend_duplicated_desktop() {
                    Ok(true) => {
                        log::info!("Windows duplicated the desktop onto the new virtual monitor; switched to Extend");
                        // It comes up at a default size, which `locate` corrects.
                        layout_changed();
                        Ok(())
                    }
                    Ok(false) => attach_monitor(monitor.adapter, monitor.target_id),
                    Err(e) => Err(e),
                };
                if let Err(e) = done {
                    log::warn!("Could not add the new virtual monitor to the desktop: {e}");
                }
            }
            if start.elapsed() >= APPEAR_TIMEOUT {
                return Err(err(format!("the monitor did not appear on the desktop at {}", mode_label(mode))));
            }
            std::thread::sleep(Duration::from_millis(50));
        }
    }
}

/// A monitor of our driver; unplugged when dropped.
struct IddMonitor {
    id: u32,
    adapter: LUID,
    target_id: u32,
    mode: Mode,
    /// The last time the mode had to be put back.
    restored: Mutex<Option<Instant>>,
    /// Dropping it ends the keep-alive thread, which unplugs the monitor.
    stop: Option<Sender<()>>,
    thread: Option<std::thread::JoinHandle<()>>,
}

impl IddMonitor {
    fn new(driver: Driver, r: wire::MonitorReply, mode: Mode, owner: Owner) -> Self {
        let (stop, stopped) = channel::<()>();
        let id = r.monitor_id;
        let work = move || {
            while matches!(stopped.recv_timeout(KEEP_ALIVE), Err(RecvTimeoutError::Timeout)) {
                if let Err(e) = driver.info() {
                    log::debug!("The display driver did not answer a keep-alive: {e}");
                }
            }
            if let Err(e) = driver.remove(id) {
                log::warn!("Could not remove virtual monitor {id}: {e}");
            }
            drop(owner);
        };
        let thread = std::thread::Builder::new().name("displayswarm-idd-monitor".into()).spawn(work);
        layout_changed();
        if let Err(e) = &thread {
            log::warn!("No keep-alive for the virtual monitor, it will not last: {e}");
        }
        IddMonitor {
            id,
            adapter: LUID { LowPart: r.adapter_luid_low, HighPart: r.adapter_luid_high },
            target_id: r.target_id,
            mode,
            restored: Mutex::new(None),
            stop: Some(stop),
            thread: thread.ok(),
        }
    }
}

impl VirtualMonitor for IddMonitor {
    fn locate(&self) -> Option<MonitorPlace> {
        let (gdi_name, region) = monitor_place(self.adapter, self.target_id)?;
        let wrong = (region.width, region.height) != (self.mode.width, self.mode.height);
        let since_change = LAST_CHANGE.lock().unwrap_or_else(|e| e.into_inner()).map(|t| t.elapsed());
        let mut restored = self.restored.lock().unwrap_or_else(|e| e.into_inner());
        if should_restore(wrong, since_change, restored.map(|t| t.elapsed())) {
            *restored = Some(Instant::now());
            log::info!("Windows set {gdi_name} to {}x{}; putting {} back", region.width, region.height, mode_label(self.mode));
            if let Err(e) = WinVdd.set_mode(&gdi_name, self.mode, None) {
                log::warn!("Could not set {} on {gdi_name}: {e}", mode_label(self.mode));
            }
            let (gdi_name, region) = monitor_place(self.adapter, self.target_id)?;
            return Some(MonitorPlace { gdi_name, region, driver_frames: Some(self.id) });
        }
        Some(MonitorPlace { gdi_name, region, driver_frames: Some(self.id) })
    }

    fn describe(&self) -> String {
        format!("DisplaySwarm Virtual Display monitor {} ({})", self.id, mode_label(self.mode))
    }
}

impl Drop for IddMonitor {
    fn drop(&mut self) {
        self.stop = None;
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
        layout_changed();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_modes_windows_changed_are_put_back() {
        let s = |n| Some(Duration::from_secs(n));
        assert!(should_restore(true, s(1), None));
        assert!(!should_restore(false, s(1), None), "already right");
        assert!(!should_restore(true, s(60), None), "the user changed it");
        assert!(!should_restore(true, None, None));
        assert!(!should_restore(true, s(1), Some(Duration::from_millis(100))), "just tried");
        assert!(should_restore(true, s(3), s(2)));
    }

    #[test]
    fn owner_tags_are_distinct_limited_and_reused() {
        let all: Vec<Owner> = std::iter::from_fn(Owner::take).collect();
        let mut tags: Vec<u64> = all.iter().map(Owner::tag).collect();
        tags.dedup();
        assert_eq!(tags.len(), wire::MAX_MONITORS as usize);
        drop(all);
        assert_eq!(Owner::take().unwrap().tag(), tags[0], "the first one again");
    }
}
