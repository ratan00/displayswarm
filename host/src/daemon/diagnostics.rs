//! Environment checks behind the UI's Diagnostics tab. Everything here blocks
//! (D-Bus round trips, opening a hardware encoder): call from a blocking task.

use std::time::Duration;

use crate::display::model::Desktop;
use crate::encoder::EncoderProbe;
use crate::ipc::proto::{DiagItem, DiagStatus};

fn item(name: &str, status: DiagStatus, detail: impl Into<String>) -> DiagItem {
    DiagItem { name: name.into(), status, detail: detail.into() }
}

/// The desktop backend's short name, as shown in the UI.
pub fn backend_name() -> &'static str {
    if crate::display::env::current_session() == crate::display::model::SessionType::X11 {
        return "randr";
    }
    match crate::display::env::current_desktop() {
        Desktop::Kde => "kscreen",
        Desktop::Gnome => "mutter",
        Desktop::Sway => "sway",
        Desktop::Hyprland => "hyprland",
        _ => "none",
    }
}

/// Opens the default encoder once (720p) and reports the back end that came up,
/// e.g. `h264_vaapi` or `x264`, and why any ahead of it did not. Opening a
/// hardware encoder takes a moment.
pub fn probe_encoder() -> EncoderProbe {
    crate::encoder::probe_default_encoder(1280, 720, 30, 4000)
}

/// The machine facts a bug report needs, as `(label, value)`. Reads a few small
/// local files (or asks Windows); no serial numbers, user or host names.
#[cfg(not(windows))]
pub fn system_info() -> Vec<(&'static str, String)> {
    use std::path::Path;
    let env = |name: &str| std::env::var(name).ok().filter(|v| !v.is_empty()).unwrap_or_else(|| "unset".into());
    let os = ["/etc/os-release", "/usr/lib/os-release"]
        .iter()
        .find_map(|p| std::fs::read_to_string(p).ok())
        .and_then(|text| pretty_name(&text))
        .unwrap_or_else(|| "unknown".into());
    let mut out = vec![
        ("OS", os),
        ("Kernel", read_trimmed(Path::new("/proc/sys/kernel/osrelease")).unwrap_or_else(|| "unknown".into())),
        ("Desktop", format!("{} (session type {})", env("XDG_CURRENT_DESKTOP"), env("XDG_SESSION_TYPE"))),
    ];
    let gpus = drm_gpus(Path::new("/sys/class/drm"), Path::new("/sys/module"));
    if gpus.is_empty() {
        out.push(("GPU", "none found in /sys/class/drm".into()));
    }
    out.extend(gpus.into_iter().map(|g| ("GPU", g)));
    out
}

#[cfg(windows)]
pub fn system_info() -> Vec<(&'static str, String)> {
    use windows::core::Interface;
    use windows::Wdk::System::SystemServices::RtlGetVersion;
    use windows::Win32::Graphics::Dxgi::{CreateDXGIFactory1, IDXGIDevice, IDXGIFactory1};
    use windows::Win32::System::SystemInformation::OSVERSIONINFOW;

    // Unlike GetVersionEx, this does not lie to programs without a manifest.
    let mut v = OSVERSIONINFOW { dwOSVersionInfoSize: std::mem::size_of::<OSVERSIONINFOW>() as u32, ..Default::default() };
    let os = if unsafe { RtlGetVersion(&mut v) }.is_ok() {
        format!("Windows {}.{} build {}", v.dwMajorVersion, v.dwMinorVersion, v.dwBuildNumber)
    } else {
        "Windows (version unknown)".into()
    };
    let mut out = vec![("OS", os)];
    let Ok(factory) = (unsafe { CreateDXGIFactory1::<IDXGIFactory1>() }) else {
        out.push(("GPU", "DXGI is unavailable".into()));
        return out;
    };
    let mut i = 0;
    while let Ok(adapter) = unsafe { factory.EnumAdapters1(i) } {
        i += 1;
        let Ok(desc) = (unsafe { adapter.GetDesc1() }) else { continue };
        let name = String::from_utf16_lossy(&desc.Description);
        // The user-mode driver version, four 16-bit parts.
        let driver = unsafe { adapter.CheckInterfaceSupport(&IDXGIDevice::IID) }
            .map(|d| format!("{}.{}.{}.{}", (d >> 48) & 0xffff, (d >> 32) & 0xffff, (d >> 16) & 0xffff, d & 0xffff))
            .unwrap_or_else(|_| "unknown".into());
        out.push((
            "GPU",
            format!("{} [{:04x}:{:04x}], driver {driver}", name.trim_end_matches('\0'), desc.VendorId, desc.DeviceId),
        ));
    }
    out
}

#[cfg(any(not(windows), test))]
fn read_trimmed(path: &std::path::Path) -> Option<String> {
    std::fs::read_to_string(path).ok().map(|s| s.trim().to_string()).filter(|s| !s.is_empty())
}

/// `PRETTY_NAME` from the text of an os-release file.
#[cfg(any(not(windows), test))]
fn pretty_name(os_release: &str) -> Option<String> {
    os_release
        .lines()
        .find_map(|l| l.strip_prefix("PRETTY_NAME="))
        .map(|v| v.trim().trim_matches(|c| c == '"' || c == '\'').to_string())
        .filter(|v| !v.is_empty())
}

/// One line per `cardN` under `drm` (`/sys/class/drm`): vendor and PCI ids,
/// kernel driver, its version where the module has one (NVIDIA; the in-tree
/// drivers are versioned by the kernel) and render node.
#[cfg(any(not(windows), test))]
fn drm_gpus(drm: &std::path::Path, modules: &std::path::Path) -> Vec<String> {
    let mut cards: Vec<(u32, std::path::PathBuf)> = std::fs::read_dir(drm)
        .into_iter()
        .flatten()
        .filter_map(|e| e.ok())
        // Connectors are "card0-DP-1": only the bare cards parse.
        .filter_map(|e| Some((e.file_name().to_str()?.strip_prefix("card")?.parse().ok()?, e.path())))
        .collect();
    cards.sort();
    cards
        .into_iter()
        .map(|(n, path)| {
            let device = path.join("device");
            let id = |file: &str| read_trimmed(&device.join(file)).map(|s| s.trim_start_matches("0x").to_string());
            let mut line = format!("card{n}:");
            if let (Some(vendor), Some(model)) = (id("vendor"), id("device")) {
                let name = match vendor.as_str() {
                    "1002" => "AMD",
                    "8086" => "Intel",
                    "10de" => "NVIDIA",
                    "1af4" => "virtio",
                    _ => "vendor",
                };
                line.push_str(&format!(" {name} [{vendor}:{model}],"));
            }
            let driver = std::fs::read_link(device.join("driver"))
                .ok()
                .and_then(|l| Some(l.file_name()?.to_string_lossy().into_owned()));
            match driver {
                Some(d) => {
                    line.push_str(&format!(" driver {d}"));
                    if let Some(v) = read_trimmed(&modules.join(&d).join("version")) {
                        line.push_str(&format!(" {v}"));
                    }
                }
                None => line.push_str(" driver unknown"),
            }
            let render = std::fs::read_dir(device.join("drm")).into_iter().flatten().filter_map(|e| e.ok());
            if let Some(node) = render.map(|e| e.file_name().to_string_lossy().into_owned()).find(|f| f.starts_with("renderD")) {
                line.push_str(&format!(", render node {node}"));
            }
            line
        })
        .collect()
}

/// Removes from one line of the debug report what must not end up in a public
/// issue: pairing PINs (they are logged so a headless PC can be paired), a
/// phone's USB serial and the user's home directory, which carries their name.
pub fn redact(line: &str, home: Option<&str>) -> String {
    let mut out = line.to_string();
    // ASCII lowering keeps byte positions, so the index is valid in `out`.
    if let Some(at) = out.to_ascii_lowercase().find("pairing pin") {
        // Everything after the words goes: the PIN's place in the line may change.
        out.truncate(at);
        out.push_str("PAIRING PIN [redacted]");
    }
    while let Some(at) = out.find("serial=Some(") {
        let end = out[at..].find("\")").map_or(out.len(), |i| at + i + 2);
        out.replace_range(at..end, "serial=[redacted]");
    }
    // A home of "/" would redact every path.
    if let Some(home) = home.filter(|h| h.len() > 1) {
        // Debug-formatted Windows paths double their backslashes.
        for form in [home.replace('\\', "\\\\"), home.to_string()] {
            out = replace_path_prefix(&out, &form, "~");
        }
    }
    out
}

/// Replaces `prefix` where it ends a path component, so `/home/al` leaves
/// `/home/alice` alone.
fn replace_path_prefix(text: &str, prefix: &str, with: &str) -> String {
    let mut parts = text.split(prefix);
    let mut out = parts.next().unwrap_or_default().to_string();
    for part in parts {
        let longer_name = part.starts_with(|c: char| c.is_alphanumeric() || c == '_' || c == '-');
        out.push_str(if longer_name { prefix } else { with });
        out.push_str(part);
    }
    out
}

/// Runs every check. `encoder` is the cached result of [`probe_encoder`].
pub fn run(encoder: Option<&str>, tray_mode: &str) -> Vec<DiagItem> {
    let mut out = Vec::new();

    let desktop = std::env::var("XDG_CURRENT_DESKTOP").unwrap_or_default();
    let session = std::env::var("XDG_SESSION_TYPE").unwrap_or_default();
    out.push(item(
        "Desktop backend",
        DiagStatus::Ok,
        format!("{} (desktop {:?}, session {:?})", backend_name(), desktop, session),
    ));

    out.push(portal_check());
    out.push(pipewire_check());

    out.push(match encoder {
        Some(e) if e == "none" => item("Video encoder", DiagStatus::Fail, "No H.264 encoder could be opened"),
        Some(e) if e.to_ascii_lowercase().contains("x264") => {
            item("Video encoder", DiagStatus::Warn, format!("{e} (software; no hardware encoder was usable)"))
        }
        Some(e) => item("Video encoder", DiagStatus::Ok, format!("{e} (hardware)")),
        None => item("Video encoder", DiagStatus::Warn, "still probing"),
    });
    out.push(vaapi_check());
    out.push(uinput_check());
    out.push(usb_check());
    out.extend(crate::transport::usbdk_installed().map(usbdk_check));

    out.push(match tray_mode {
        "tray" => item("Tray", DiagStatus::Ok, "StatusNotifierItem registered"),
        "notifications" => item(
            "Tray",
            DiagStatus::Warn,
            "No StatusNotifierHost (on GNOME install the AppIndicator extension); using notifications",
        ),
        _ => item("Tray", DiagStatus::Warn, "disabled"),
    });

    let unit = super::autostart::unit_installed();
    if !cfg!(windows) { out.push(item(
        "systemd user service",
        if unit { DiagStatus::Ok } else { DiagStatus::Warn },
        if unit {
            format!("{} installed", super::autostart::UNIT)
        } else {
            format!("{} not installed (run host/dist/install.sh)", super::autostart::UNIT)
        },
    )); }
    out.push(match crate::devices::DeviceStore::default_path() {
        Some(p) => item("Device store", DiagStatus::Ok, p.display().to_string()),
        None => item("Device store", DiagStatus::Warn, "no config directory; roles are not remembered"),
    });
    out
}

fn portal_check() -> DiagItem {
    let name = "Screen-capture portal";
    // zbus waits for ever by default, and a wedged portal must not hang the
    // diagnostics or the debug report.
    let conn = zbus::blocking::connection::Builder::session()
        .and_then(|b| b.method_timeout(Duration::from_secs(3)).build());
    let conn = match conn {
        Ok(c) => c,
        Err(e) => return item(name, DiagStatus::Fail, format!("no session bus: {e}")),
    };
    let proxy = zbus::blocking::Proxy::new(
        &conn,
        "org.freedesktop.portal.Desktop",
        "/org/freedesktop/portal/desktop",
        "org.freedesktop.portal.ScreenCast",
    );
    match proxy.and_then(|p| p.get_property::<u32>("version")) {
        Ok(v) => item(name, DiagStatus::Ok, format!("org.freedesktop.portal.ScreenCast version {v}")),
        Err(e) => item(name, DiagStatus::Fail, format!("ScreenCast portal unavailable: {e}")),
    }
}

fn pipewire_check() -> DiagItem {
    let name = "PipeWire";
    let remote = std::env::var("PIPEWIRE_REMOTE").unwrap_or_else(|_| "pipewire-0".into());
    let path = if remote.starts_with('/') {
        std::path::PathBuf::from(&remote)
    } else {
        std::path::PathBuf::from(std::env::var_os("XDG_RUNTIME_DIR").unwrap_or_default()).join(&remote)
    };
    if path.exists() {
        item(name, DiagStatus::Ok, format!("socket {}", path.display()))
    } else {
        item(name, DiagStatus::Fail, format!("no PipeWire socket at {}", path.display()))
    }
}

fn vaapi_check() -> DiagItem {
    let name = "VAAPI render node";
    let nodes: Vec<String> = std::fs::read_dir("/dev/dri")
        .map(|d| {
            d.filter_map(|e| e.ok())
                .map(|e| e.path())
                .filter(|p| p.file_name().map(|n| n.to_string_lossy().starts_with("renderD")).unwrap_or(false))
                .map(|p| p.display().to_string())
                .collect()
        })
        .unwrap_or_default();
    if nodes.is_empty() {
        return item(name, DiagStatus::Warn, "no /dev/dri/renderD* node; only software encoding is possible");
    }
    let usable: Vec<&String> = nodes
        .iter()
        .filter(|n| std::fs::OpenOptions::new().read(true).write(true).open(n).is_ok())
        .collect();
    if usable.is_empty() {
        item(name, DiagStatus::Warn, format!("{} exists but is not accessible (video/render group?)", nodes.join(", ")))
    } else {
        item(name, DiagStatus::Ok, usable.iter().map(|s| s.as_str()).collect::<Vec<_>>().join(", "))
    }
}

fn uinput_check() -> DiagItem {
    let name = "uinput (pen, touch, keyboard)";
    match std::fs::OpenOptions::new().write(true).open("/dev/uinput") {
        Ok(_) => item(name, DiagStatus::Ok, "/dev/uinput is writable"),
        Err(e) => item(name, DiagStatus::Fail, format!("/dev/uinput: {e} (add a udev rule or join the input group)")),
    }
}

fn usb_check() -> DiagItem {
    use nusb::MaybeFuture;
    let name = "USB (AOA)";
    match nusb::list_devices().wait() {
        Ok(devs) => item(name, DiagStatus::Ok, format!("{} USB devices visible", devs.count())),
        Err(e) => item(name, DiagStatus::Fail, format!("cannot enumerate USB devices: {e}")),
    }
}

fn usbdk_check(installed: bool) -> DiagItem {
    let name = "UsbDk (USB without USB debugging)";
    if installed {
        item(name, DiagStatus::Ok, "installed; phones can connect by USB with USB debugging off")
    } else {
        item(
            name,
            DiagStatus::Warn,
            "not installed; most phones then connect by USB only with USB debugging on. Wi-Fi is not affected",
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_missing_usbdk_is_a_warning_that_names_the_consequence() {
        assert_eq!(usbdk_check(true).status, DiagStatus::Ok);
        let missing = usbdk_check(false);
        assert_eq!(missing.status, DiagStatus::Warn);
        assert!(missing.detail.contains("USB debugging on") && missing.detail.contains("Wi-Fi"));
    }

    #[test]
    fn checks_always_produce_the_core_items() {
        // Outcomes depend on the machine; the set of checks does not.
        let items = run(Some("libx264"), "none");
        for want in ["Desktop backend", "Screen-capture portal", "PipeWire", "Video encoder", "Tray"] {
            assert!(items.iter().any(|i| i.name == want), "missing {want}");
        }
        let enc = items.iter().find(|i| i.name == "Video encoder").unwrap();
        assert_eq!(enc.status, DiagStatus::Warn);
    }

    #[test]
    fn pairing_pins_never_reach_the_report() {
        // The two formats transport/pairing.rs logs, and the notification's.
        for line in [
            "12:00:00 INFO  PAIRING PIN: 493817 (valid 120 s)",
            "12:00:00 INFO  PAIRING PIN for \"Pixel\" (abc123): 493817",
            "12:00:00 DEBUG summary=DisplaySwarm pairing PIN: 493817",
        ] {
            let out = redact(line, None);
            assert!(!out.contains("493817"), "{out}");
            assert!(out.starts_with("12:00:00 ") && out.ends_with("PAIRING PIN [redacted]"), "{out}");
        }
    }

    #[test]
    fn serial_and_home_directory_are_removed() {
        let line = "AOA device identity: serial=Some(\"R58M123ABC\") path=1-2";
        assert_eq!(redact(line, None), "AOA device identity: serial=[redacted] path=1-2");
        let line = "Device store: /home/al/.config/x, \"/home/al\" but /home/alice/y";
        assert_eq!(redact(line, Some("/home/al")), "Device store: ~/.config/x, \"~\" but /home/alice/y");
        assert_eq!(redact(r"C:\\Users\\al\\x and C:\Users\al\y", Some(r"C:\Users\al")), r"~\\x and ~\y");
        assert_eq!(redact("/etc/x", Some("/")), "/etc/x");
    }

    #[test]
    fn os_release_pretty_name() {
        assert_eq!(pretty_name("NAME=x\nPRETTY_NAME=\"Fedora 43\"\n").as_deref(), Some("Fedora 43"));
        assert_eq!(pretty_name("PRETTY_NAME='Arch'").as_deref(), Some("Arch"));
        assert_eq!(pretty_name("NAME=x"), None);
    }

    #[cfg(unix)]
    #[test]
    fn gpus_are_read_from_sysfs() {
        let root = std::env::temp_dir().join(format!("ds-drm-{}", std::process::id()));
        let device = root.join("drm/card1/device");
        std::fs::create_dir_all(device.join("drm/renderD128")).unwrap();
        std::fs::create_dir_all(root.join("drm/card1-DP-1")).unwrap();
        std::fs::create_dir_all(root.join("module/nvidia")).unwrap();
        std::fs::write(device.join("vendor"), "0x10de\n").unwrap();
        std::fs::write(device.join("device"), "0x2684\n").unwrap();
        std::fs::write(root.join("module/nvidia/version"), "565.77\n").unwrap();
        std::os::unix::fs::symlink("../../bus/pci/drivers/nvidia", device.join("driver")).unwrap();
        let found = drm_gpus(&root.join("drm"), &root.join("module"));
        let _ = std::fs::remove_dir_all(&root);
        assert_eq!(found, ["card1: NVIDIA [10de:2684], driver nvidia 565.77, render node renderD128"]);
    }
}
