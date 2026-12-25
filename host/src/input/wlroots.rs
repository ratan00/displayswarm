//! Sway and Hyprland: tie the pen and touchscreen to one output with the
//! compositor's own input settings, so their coordinates stay as they are.
//!
//! Both address devices by name, so two phones at once share one setting; the
//! last mapping wins.

use crate::display::wlroots::{Compositor, Ipc};

/// A uinput device the mapping applies to.
pub struct Device {
    pub vendor: u16,
    pub product: u16,
    pub name: &'static str,
}

/// Sway's input identifier: decimal ids and the name with `_` for spaces.
fn sway_identifier(d: &Device) -> String {
    format!("{}:{}:{}", d.vendor, d.product, d.name.replace(' ', "_"))
}

/// Hyprland's device name: lower case with `-` for spaces.
fn hyprland_name(d: &Device) -> String {
    d.name.to_ascii_lowercase().replace([' ', '(', ')'], "-")
}

/// The tool and arguments that map `device` onto `output`, or back onto the
/// whole desktop for `None`.
pub fn map_command(compositor: Compositor, device: &Device, output: Option<&str>) -> (&'static str, Vec<String>) {
    let args = |words: &[&str]| words.iter().map(|s| s.to_string()).collect();
    match compositor {
        Compositor::Sway => {
            let id = sway_identifier(device);
            ("swaymsg", args(&["-r", "--", "input", &id, "map_to_output", output.unwrap_or("*")]))
        }
        Compositor::Hyprland => {
            let key = format!("device[{}]:output", hyprland_name(device));
            ("hyprctl", args(&["keyword", &key, output.unwrap_or("")]))
        }
    }
}

/// Maps every device, stopping at the first the compositor refuses.
pub fn map_devices(ipc: &dyn Ipc, compositor: Compositor, devices: &[Device], output: Option<&str>) -> Result<(), String> {
    for device in devices {
        let (program, args) = map_command(compositor, device, output);
        let reply = ipc.run(program, &args)?;
        match compositor {
            Compositor::Sway => crate::display::backends::sway::check_reply(&reply)?,
            Compositor::Hyprland => crate::display::backends::hyprland::check_reply(&reply)?,
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    const TOUCH: Device = Device { vendor: 0x056a, product: 0x0301, name: "DisplaySwarm Virtual Touchscreen" };

    #[test]
    fn builds_each_compositors_mapping_command() {
        let (program, args) = map_command(Compositor::Sway, &TOUCH, Some("HEADLESS-2"));
        assert_eq!(program, "swaymsg");
        assert_eq!(args, ["-r", "--", "input", "1386:769:DisplaySwarm_Virtual_Touchscreen", "map_to_output", "HEADLESS-2"]);
        assert_eq!(map_command(Compositor::Sway, &TOUCH, None).1.last().unwrap(), "*");
        let (program, args) = map_command(Compositor::Hyprland, &TOUCH, Some("displayswarm-a"));
        assert_eq!(program, "hyprctl");
        assert_eq!(args, ["keyword", "device[displayswarm-virtual-touchscreen]:output", "displayswarm-a"]);
        assert_eq!(map_command(Compositor::Hyprland, &TOUCH, None).1[2], "");
    }
}
