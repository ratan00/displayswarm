//! The AOA mode switch through UsbDk, for phones without a WinUSB interface.
//!
//! The switch is three vendor control requests to the phone. Windows only lets
//! a program send those through an interface bound to WinUSB, and in its normal
//! mode a phone usually has none: MTP, modem and the composite parent belong to
//! their own drivers (Samsung: `dg_ssudbus`). The ADB interface is WinUSB, but
//! only with USB debugging on, which [`super::winusb_control`] relies on.
//!
//! UsbDk (Red Hat, Apache-2.0, signed) is a filter driver that lets a program
//! take a whole device away from its driver stack ("redirect"), send it any
//! transfer, and give it back. The phone answers the switch by re-enumerating
//! as `18D1:2D0x`, whose accessory interface DisplaySwarm's own WinUSB INF binds,
//! so UsbDk is only needed for the moment of the switch.
//!
//! UsbDk is optional: `UsbDkHelper.dll` is loaded from System32 at runtime, and
//! without it nothing here is used. Its ABI (from UsbDk's `UsbDkData.h` and
//! `UsbDkHelper.h`, x64): `USB_DK_DEVICE_INFO` is two `WCHAR[200]` ids, three
//! `ULONG64`s and the 18-byte device descriptor (848 bytes with padding; checked
//! against a live device list), and a control transfer is one buffer holding the
//! 8-byte setup packet followed by the data stage, as libusb's UsbDk backend
//! sends it.

use std::ffi::c_void;
use std::sync::OnceLock;
use std::time::Duration;

use windows::core::{s, w, PCWSTR};
use windows::Win32::Foundation::{CloseHandle, HANDLE, WAIT_OBJECT_0};
use windows::Win32::System::LibraryLoader::{GetProcAddress, LoadLibraryExW, LOAD_LIBRARY_SEARCH_SYSTEM32};
use windows::Win32::System::Threading::{CreateEventW, WaitForSingleObject};
use windows::Win32::System::IO::{CancelIoEx, GetOverlappedResult, OVERLAPPED};

const MAX_DEVICE_ID_LEN: usize = 200;
/// Longest a control request may take before it is cancelled.
const TRANSFER_TIMEOUT: Duration = Duration::from_millis(2000);

#[repr(C)]
#[derive(Clone, Copy)]
struct DeviceId {
    device_id: [u16; MAX_DEVICE_ID_LEN],
    instance_id: [u16; MAX_DEVICE_ID_LEN],
}

#[repr(C)]
#[derive(Clone, Copy)]
struct DeviceInfo {
    id: DeviceId,
    filter_id: u64,
    port: u64,
    speed: u64,
    descriptor: [u8; 18],
}
const _: () = assert!(std::mem::size_of::<DeviceInfo>() == 848);

/// `USB_DK_TRANSFER_REQUEST` with its nested result structs flattened.
#[repr(C)]
struct TransferRequest {
    endpoint_address: u64,
    buffer: *mut c_void,
    buffer_length: u64,
    transfer_type: u64,
    iso_packets_array_size: u64,
    iso_packets_array: *mut c_void,
    bytes_transferred: u64,
    usbd_status: u64,
    iso_results_array: *mut c_void,
}

const CONTROL_TRANSFER: u64 = 0;
const TRANSFER_FAILURE: i32 = 0;
const TRANSFER_SUCCESS_ASYNC: i32 = 2;

type GetDevicesListFn = unsafe extern "C" fn(*mut *mut DeviceInfo, *mut u32) -> i32;
type ReleaseDevicesListFn = unsafe extern "C" fn(*mut DeviceInfo);
type StartRedirectFn = unsafe extern "C" fn(*const DeviceId) -> HANDLE;
type StopRedirectFn = unsafe extern "C" fn(HANDLE) -> i32;
type PipeFn = unsafe extern "C" fn(HANDLE, *mut TransferRequest, *mut OVERLAPPED) -> i32;
type SystemHandleFn = unsafe extern "C" fn(HANDLE) -> HANDLE;

struct Api {
    get_devices_list: GetDevicesListFn,
    release_devices_list: ReleaseDevicesListFn,
    start_redirect: StartRedirectFn,
    stop_redirect: StopRedirectFn,
    read_pipe: PipeFn,
    write_pipe: PipeFn,
    system_handle: SystemHandleFn,
}

fn api() -> Option<&'static Api> {
    static API: OnceLock<Api> = OnceLock::new();
    if let Some(api) = API.get() {
        return Some(api);
    }
    // Only success is kept: UsbDk may be installed while DisplaySwarm runs.
    let api = (|| {
        // Safety: System32 only (no search of the working directory), and each
        // symbol is cast to the signature UsbDkHelper.h declares for it.
        unsafe {
            let lib = LoadLibraryExW(w!("UsbDkHelper.dll"), HANDLE::default(), LOAD_LIBRARY_SEARCH_SYSTEM32).ok()?;
            macro_rules! sym {
                ($name:expr) => {
                    std::mem::transmute(GetProcAddress(lib, $name)?)
                };
            }
            let api = Api {
                get_devices_list: sym!(s!("UsbDk_GetDevicesList")),
                release_devices_list: sym!(s!("UsbDk_ReleaseDevicesList")),
                start_redirect: sym!(s!("UsbDk_StartRedirect")),
                stop_redirect: sym!(s!("UsbDk_StopRedirect")),
                read_pipe: sym!(s!("UsbDk_ReadPipe")),
                write_pipe: sym!(s!("UsbDk_WritePipe")),
                system_handle: sym!(s!("UsbDk_GetRedirectorSystemHandle")),
            };
            log::debug!("UsbDk helper loaded");
            Some(api)
        }
    })()?;
    Some(API.get_or_init(|| api))
}

/// Whether UsbDk is installed (its helper library loads).
pub fn available() -> bool {
    api().is_some()
}

fn wide_to_string(w: &[u16]) -> String {
    let end = w.iter().position(|&c| c == 0).unwrap_or(w.len());
    String::from_utf16_lossy(&w[..end])
}

/// Which UsbDk device is the one nusb lists as `instance_id`
/// (`USB\VID_04E8&PID_6860\R9ZY303LZ0E`), falling back to vendor and product
/// id. Pure, for tests: `(device id, instance id, vid, pid)` per device.
fn pick(devices: &[(String, String, u16, u16)], vid: u16, pid: u16, instance_id: &str) -> Option<usize> {
    let by_instance = devices
        .iter()
        .position(|(dev, inst, _, _)| format!("{dev}\\{inst}").eq_ignore_ascii_case(instance_id));
    by_instance.or_else(|| devices.iter().position(|&(_, _, v, p)| v == vid && p == pid))
}

/// A device taken from its driver stack. Dropping it gives the device back
/// (after a successful switch the device is gone anyway; that is fine).
pub struct Redirected {
    api: &'static Api,
    handle: HANDLE,
}

// Safety: the UsbDk handle is a file handle, usable from any thread, and each
// transfer has its own buffer, request and event (as `WinUsbControl`).
unsafe impl Send for Redirected {}
unsafe impl Sync for Redirected {}

impl Drop for Redirected {
    fn drop(&mut self) {
        // Giving the device back waits for its driver stack to return, which
        // must not block the async runtime this is dropped on.
        let (stop, handle) = (self.api.stop_redirect, SendHandle(self.handle));
        let _ = std::thread::Builder::new().name("displayswarm-usbdk-stop".into()).spawn(move || {
            let handle = handle;
            // Safety: `handle` came from a successful `UsbDk_StartRedirect` and is stopped once.
            unsafe { stop(handle.0) };
        });
    }
}

struct SendHandle(HANDLE);
// Safety: see `Redirected`.
unsafe impl Send for SendHandle {}

/// Redirects the device nusb knows as `instance_id` (or the first with this
/// vendor and product id). Blocks until UsbDk has it, typically under a second.
pub fn redirect(vid: u16, pid: u16, instance_id: &str) -> Result<Redirected, String> {
    let api = api().ok_or("UsbDk is not installed")?;
    // Safety: the list is read within its length and released once.
    let id = unsafe {
        let (mut list, mut n) = (std::ptr::null_mut::<DeviceInfo>(), 0u32);
        if (api.get_devices_list)(&mut list, &mut n) == 0 {
            return Err(format!("UsbDk could not list devices ({})", std::io::Error::last_os_error()));
        }
        let devices = std::slice::from_raw_parts(list, n as usize);
        let keys: Vec<(String, String, u16, u16)> = devices
            .iter()
            .map(|d| {
                let v = u16::from_le_bytes([d.descriptor[8], d.descriptor[9]]);
                let p = u16::from_le_bytes([d.descriptor[10], d.descriptor[11]]);
                (wide_to_string(&d.id.device_id), wide_to_string(&d.id.instance_id), v, p)
            })
            .collect();
        let found = pick(&keys, vid, pid, instance_id).map(|i| devices[i].id);
        (api.release_devices_list)(list);
        found.ok_or_else(|| format!("UsbDk does not list {vid:04x}:{pid:04x}"))?
    };
    // Safety: `id` is a copy of an entry UsbDk listed.
    let handle = unsafe { (api.start_redirect)(&id) };
    if handle.is_invalid() || handle.0.is_null() {
        return Err(format!("UsbDk could not take the device ({})", std::io::Error::last_os_error()));
    }
    Ok(Redirected { api, handle })
}

impl Redirected {
    /// One control transfer; returns the bytes UsbDk reports transferred.
    fn control(&self, request_type: u8, request: u8, index: u16, data: &mut [u8]) -> Result<usize, String> {
        let len = u16::try_from(data.len()).map_err(|_| "control data too long".to_string())?;
        let mut buf = Vec::with_capacity(8 + data.len());
        buf.push(request_type);
        buf.push(request);
        buf.extend_from_slice(&0u16.to_le_bytes()); // wValue
        buf.extend_from_slice(&index.to_le_bytes());
        buf.extend_from_slice(&len.to_le_bytes());
        buf.extend_from_slice(data);
        let mut req = TransferRequest {
            endpoint_address: 0,
            buffer: buf.as_mut_ptr().cast(),
            buffer_length: buf.len() as u64,
            transfer_type: CONTROL_TRANSFER,
            iso_packets_array_size: 0,
            iso_packets_array: std::ptr::null_mut(),
            bytes_transferred: 0,
            usbd_status: 0,
            iso_results_array: std::ptr::null_mut(),
        };
        let device_to_host = request_type & 0x80 != 0;
        // Safety: `buf`, `req` and `ov` outlive the transfer: an async one is
        // waited for (or cancelled and then waited for) before they drop.
        unsafe {
            let event = CreateEventW(None, true, false, PCWSTR::null()).map_err(|e| format!("CreateEvent: {e}"))?;
            let mut ov = OVERLAPPED { hEvent: event, ..Default::default() };
            let pipe = if device_to_host { self.api.read_pipe } else { self.api.write_pipe };
            let result = pipe(self.handle, &mut req, &mut ov);
            let outcome = match result {
                TRANSFER_FAILURE => Err(format!("transfer refused ({})", std::io::Error::last_os_error())),
                TRANSFER_SUCCESS_ASYNC => {
                    let sys = (self.api.system_handle)(self.handle);
                    if WaitForSingleObject(event, TRANSFER_TIMEOUT.as_millis() as u32) != WAIT_OBJECT_0 {
                        let _ = CancelIoEx(sys, Some(&ov));
                    }
                    let mut n = 0u32;
                    GetOverlappedResult(sys, &ov, &mut n, true).map_err(|e| format!("transfer failed ({e})"))
                }
                _ => Ok(()),
            };
            let _ = CloseHandle(event);
            outcome?;
        }
        if req.usbd_status != 0 {
            return Err(format!("USBD status {:#010x}", req.usbd_status));
        }
        if device_to_host {
            data.copy_from_slice(&buf[8..]);
        }
        Ok(req.bytes_transferred as usize)
    }

    pub fn vendor_in(&self, request: u8, length: u16) -> Result<Vec<u8>, String> {
        let mut data = vec![0u8; length as usize];
        self.control(0xC0, request, 0, &mut data)?;
        Ok(data)
    }

    pub fn vendor_out(&self, request: u8, index: u16, data: &[u8]) -> Result<(), String> {
        let mut data = data.to_vec();
        self.control(0x40, request, index, &mut data).map(|_| ())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_phone_is_found_by_instance_id_then_by_ids() {
        let devices = vec![
            ("USB\\VID_3554&PID_FC00".to_string(), "1".to_string(), 0x3554, 0xfc00),
            ("USB\\VID_04E8&PID_6860".to_string(), "R9ZY303LZ0E".to_string(), 0x04e8, 0x6860),
            ("USB\\VID_04E8&PID_6860".to_string(), "OTHER".to_string(), 0x04e8, 0x6860),
        ];
        assert_eq!(pick(&devices, 0x04e8, 0x6860, r"USB\VID_04E8&PID_6860\other"), Some(2), "case-insensitive");
        assert_eq!(pick(&devices, 0x04e8, 0x6860, r"USB\VID_04E8&PID_6860\R9ZY303LZ0E"), Some(1));
        assert_eq!(pick(&devices, 0x04e8, 0x6860, "unknown"), Some(1), "first with the ids");
        assert_eq!(pick(&devices, 0x1234, 0x5678, "unknown"), None);
    }
}
