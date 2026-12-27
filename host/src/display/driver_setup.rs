//! Finding out whether DisplaySwarm's own display driver is there, and
//! installing it: the files ship in a `driver` folder next to the program
//! (built by `driver/idd/build.ps1`), and `install.ps1` among them does the
//! work in one elevated PowerShell run, so with one administrator prompt.

/// Command-line flag that installs the display driver (elevated).
pub const INSTALL_FLAG: &str = "--install-display-driver";
/// Command-line flag that removes it and its certificate (elevated).
pub const UNINSTALL_FLAG: &str = "--uninstall-display-driver";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DriverState {
    /// Installed and usable, or not something to install (turned off, not Windows).
    Ready,
    Missing,
    /// Installed, but it speaks another version than this program.
    Outdated,
    /// Installed, but it does not answer; installing again may repair it.
    Broken,
}

/// `answer`: the installed driver's protocol version, `None` without a driver.
#[cfg_attr(not(windows), allow(dead_code))]
fn judge(turned_off: bool, answer: Result<Option<u32>, String>, wanted: u32) -> DriverState {
    match answer {
        _ if turned_off => DriverState::Ready,
        Ok(Some(v)) if v == wanted => DriverState::Ready,
        Ok(Some(_)) => DriverState::Outdated,
        Ok(None) => DriverState::Missing,
        Err(_) => DriverState::Broken,
    }
}

/// Handles the display driver's CLI flags. `Some(exit code)` if `arg` was one.
pub fn handle_flag(arg: &str) -> Option<i32> {
    let uninstall = match arg {
        INSTALL_FLAG => false,
        UNINSTALL_FLAG => true,
        _ => return None,
    };
    Some(match run(uninstall) {
        Ok(done) => {
            println!("{done}");
            0
        }
        Err(e) => {
            eprintln!("{e}");
            1
        }
    })
}

/// Installs the driver, or updates it. Blocks while Windows asks for permission.
pub fn install() -> Result<String, String> {
    run(false)
}

#[cfg(not(windows))]
mod imp {
    pub fn state() -> super::DriverState {
        super::DriverState::Ready
    }
    pub fn can_install() -> bool {
        false
    }
    pub fn run(_uninstall: bool) -> Result<String, String> {
        Err("The display driver is only needed on Windows".into())
    }
    pub fn declined() -> bool {
        true
    }
    pub fn set_declined() {}
}

#[cfg(windows)]
mod imp {
    use super::{judge, DriverState};
    use crate::display::virtual_monitor::idd_contract::PROTOCOL_VERSION;
    use crate::display::windows_idd::{Driver, OWN_DRIVER_ENV};
    use crate::transport::usb_driver::{ps_quoted, run_script_elevated};
    use std::path::{Path, PathBuf};

    const FILES: [&str; 4] = ["displayswarm-idd.dll", "displayswarm-idd.inf", "displayswarm-idd-ctl.exe", "install.ps1"];

    pub fn state() -> DriverState {
        let off = std::env::var(OWN_DRIVER_ENV).is_ok_and(|v| v == "0");
        let answer = Driver::open().and_then(|d| d.map(|d| d.info().map(|i| i.version).map_err(|e| e.to_string())).transpose());
        judge(off, answer, PROTOCOL_VERSION)
    }

    fn complete(dir: &Path) -> bool {
        FILES.iter().all(|f| dir.join(f).is_file())
    }

    /// The driver's files: next to the program, or in the source tree it was
    /// built in.
    fn package_dir() -> Option<PathBuf> {
        let exe = std::env::current_exe().ok()?;
        let shipped = exe.parent()?.join("driver");
        if complete(&shipped) {
            return Some(shipped);
        }
        exe.ancestors().map(|d| d.join("driver").join("idd").join("out")).find(|d| complete(d))
    }

    pub fn can_install() -> bool {
        package_dir().is_some()
    }

    pub fn run(uninstall: bool) -> Result<String, String> {
        let dir = package_dir().ok_or("The display driver's files are missing. Unzip DisplaySwarm again and keep its \"driver\" folder next to the program.")?;
        let log = std::env::temp_dir().join(format!("displayswarm-display-driver-{}.log", std::process::id()));
        let args = format!(
            "-NoProfile -ExecutionPolicy Bypass -File {} -LogFile {}{}",
            ps_quoted(&dir.join("install.ps1")),
            ps_quoted(&log),
            if uninstall { " -Uninstall" } else { "" }
        );
        let status = run_script_elevated(&args)?;
        let bytes = std::fs::read(&log).unwrap_or_default();
        let _ = std::fs::remove_file(&log);
        let text = String::from_utf8_lossy(&bytes);
        log::info!("Display driver {}: {status}\n{}", if uninstall { "removal" } else { "installation" }, text.trim());
        if !status.success() {
            return Err(super::failure(&text));
        }
        if uninstall {
            return Ok("The display driver was removed.".into());
        }
        // The device appears a moment after the installer is done.
        for _ in 0..20 {
            if state() == DriverState::Ready {
                return Ok("The display driver is installed. Extend is available within half a minute.".into());
            }
            std::thread::sleep(std::time::Duration::from_millis(500));
        }
        Err("The display driver was installed but does not answer yet. Restart Windows to finish.".into())
    }

    /// Where "Not now" is remembered.
    fn marker() -> Option<PathBuf> {
        let base = std::env::var_os("LOCALAPPDATA").filter(|v| !v.is_empty())?;
        Some(PathBuf::from(base).join("displayswarm").join("display-driver-declined"))
    }

    pub fn declined() -> bool {
        marker().and_then(|m| std::fs::read_to_string(m).ok()).is_some_and(|v| v.trim() == PROTOCOL_VERSION.to_string())
    }

    pub fn set_declined() {
        if let Some(m) = marker() {
            let _ = m.parent().map(std::fs::create_dir_all);
            if let Err(e) = std::fs::write(&m, PROTOCOL_VERSION.to_string()) {
                log::warn!("Could not remember the answer about the display driver: {e}");
            }
        }
    }
}

/// Whether the driver is installed and fits. Asks the driver: a few ms.
pub use imp::state;
/// Whether this copy of DisplaySwarm carries the driver's files.
pub use imp::can_install;
/// Whether the user said "Not now" to this version of the driver.
pub use imp::{declined, set_declined};
use imp::run;

/// What to tell the user about a failed run of `install.ps1`. Without a log it
/// never started: the administrator prompt was answered with No.
#[cfg_attr(not(windows), allow(dead_code))]
fn failure(log: &str) -> String {
    match log.lines().rev().find_map(|l| l.trim().strip_prefix("ERROR: ")) {
        Some(why) => format!("The display driver was not installed: {why}"),
        None if log.trim().is_empty() => "The display driver was not installed: Windows' administrator prompt was declined.".into(),
        None => "The display driver was not installed. Diagnostics > Log says more.".into(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_state_follows_what_the_driver_answers() {
        assert_eq!(judge(false, Ok(Some(2)), 2), DriverState::Ready);
        assert_eq!(judge(false, Ok(Some(1)), 2), DriverState::Outdated);
        assert_eq!(judge(false, Ok(None), 2), DriverState::Missing);
        assert_eq!(judge(false, Err("no answer".into()), 2), DriverState::Broken);
        // Turned off by the user: nothing to offer.
        assert_eq!(judge(true, Ok(None), 2), DriverState::Ready);
    }

    #[test]
    fn a_failed_installation_says_why() {
        assert!(failure("").contains("declined"));
        assert!(failure("Transcript started\r\nundoing: x\r\nERROR: signing failed: y\r\nTranscript ended").ends_with("signing failed: y"));
        assert!(failure("Transcript started").contains("Log"));
    }

    #[test]
    fn unrelated_flags_are_ignored() {
        assert_eq!(handle_flag("--no-tray"), None);
    }
}
