//! Hyprland's monitors through `hyprctl`: parsing `monitors all` and building
//! the commands. Running them, and the lifetime of the phone's output, is
//! [`crate::display::wlroots`].
//!
//! Written from Hyprland's documented interface and not yet run against a real
//! Hyprland.

use crate::display::model::Mode;
use crate::display::virtual_monitor::hz_text;
use crate::display::wlroots::WlrOutput;
use crate::display::OutputRegion;
use serde_json::Value;

pub const PROGRAM: &str = "hyprctl";

fn args(words: &[&str]) -> Vec<String> {
    words.iter().map(|s| s.to_string()).collect()
}

/// `hyprctl -j monitors all`: disabled monitors too.
pub fn list_args() -> Vec<String> {
    args(&["-j", "monitors", "all"])
}

pub fn create_args(name: &str) -> Vec<String> {
    args(&["output", "create", "headless", name])
}

pub fn remove_args(name: &str) -> Vec<String> {
    args(&["output", "remove", name])
}

/// Hyprland sets mode, position and scale in one `monitor` rule, so every
/// change restates all three.
pub fn monitor_args(name: &str, mode: Mode, x: i32, y: i32, percent: u32) -> Vec<String> {
    let rule = format!(
        "{name},{}x{}@{},{x}x{y},{}",
        mode.width,
        mode.height,
        hz_text(mode.refresh_mhz),
        percent as f64 / 100.0
    );
    args(&["keyword", "monitor", &rule])
}

/// The monitors in `hyprctl -j monitors all`. `width`/`height` are the mode in
/// pixels; the region is that rotated by `transform` and divided by `scale`.
pub fn parse_outputs(json: &str) -> Result<Vec<WlrOutput>, String> {
    let value: Value = serde_json::from_str(json).map_err(|e| format!("unreadable hyprctl monitor list: {e}"))?;
    let list = value.as_array().ok_or("hyprctl did not return a list of monitors")?;
    Ok(list
        .iter()
        .filter_map(|m| {
            let name = m.get("name")?.as_str()?.to_string();
            let enabled = !m.get("disabled").and_then(Value::as_bool).unwrap_or(false);
            let int = |k: &str| m.get(k).and_then(Value::as_i64).unwrap_or(0);
            let scale = m.get("scale").and_then(Value::as_f64).filter(|s| *s > 0.0).unwrap_or(1.0);
            let mode = Mode {
                width: int("width").max(0) as u32,
                height: int("height").max(0) as u32,
                refresh_mhz: (m.get("refreshRate").and_then(Value::as_f64).unwrap_or(0.0) * 1000.0).round() as u32,
            };
            let logical = |px: u32| (px as f64 / scale).round() as u32;
            // Odd transforms are the quarter turns.
            let (w, h) = if int("transform") % 2 == 1 { (mode.height, mode.width) } else { (mode.width, mode.height) };
            let shown = enabled && w > 0 && h > 0;
            let region = shown.then(|| OutputRegion {
                x: int("x") as i32,
                y: int("y") as i32,
                width: logical(w),
                height: logical(h),
            });
            let mirror_of = m
                .get("mirrorOf")
                .and_then(Value::as_str)
                .filter(|s| !s.is_empty() && *s != "none")
                .map(String::from);
            Some(WlrOutput { name, enabled, region, mode: shown.then_some(mode), scale, mirror_of })
        })
        .collect())
}

/// `hyprctl` exits 0 even when it refuses; success is the word `ok`.
pub fn check_reply(reply: &str) -> Result<(), String> {
    match reply.trim() {
        "ok" => Ok(()),
        other => Err(format!("hyprctl: {}", if other.is_empty() { "no reply" } else { other })),
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    /// `hyprctl -j monitors all`, trimmed to the fields that are read plus a few
    /// that are not: a panel, a headless output rotated a quarter turn at 200%,
    /// and a disabled connector.
    pub(crate) const MONITORS: &str = r#"[{
        "id": 0, "name": "eDP-1", "description": "Panel", "width": 2560, "height": 1600,
        "refreshRate": 165.00400, "x": 0, "y": 0, "scale": 1.60, "transform": 0,
        "focused": true, "dpmsStatus": true, "disabled": false, "mirrorOf": "none"
    },{
        "id": 1, "name": "displayswarm-e41699b8", "description": "", "width": 1080, "height": 2400,
        "refreshRate": 60.00000, "x": 1600, "y": 0, "scale": 2.00, "transform": 1,
        "focused": false, "disabled": false, "mirrorOf": "none"
    },{
        "id": -1, "name": "HDMI-A-1", "width": 0, "height": 0, "refreshRate": 0.0,
        "x": 0, "y": 0, "scale": 1.00, "transform": 0, "disabled": true, "mirrorOf": "none"
    }]"#;

    #[test]
    fn regions_are_logical_and_follow_the_transform() {
        let o = parse_outputs(MONITORS).unwrap();
        assert_eq!(o[0].region, Some(OutputRegion { x: 0, y: 0, width: 1600, height: 1000 }));
        assert_eq!(o[0].mode, Some(Mode { width: 2560, height: 1600, refresh_mhz: 165_004 }));
        assert_eq!(o[1].region, Some(OutputRegion { x: 1600, y: 0, width: 1200, height: 540 }));
        assert!(!o[2].enabled && o[2].region.is_none());
        assert_eq!(o[1].mirror_of, None);
        let mirrored = MONITORS.replacen(r#""mirrorOf": "none""#, r#""mirrorOf": "1""#, 1);
        assert_eq!(parse_outputs(&mirrored).unwrap()[0].mirror_of.as_deref(), Some("1"));
        assert!(parse_outputs("unknown request").is_err());
    }

    #[test]
    fn builds_the_commands() {
        assert_eq!(create_args("displayswarm-a"), ["output", "create", "headless", "displayswarm-a"]);
        assert_eq!(remove_args("displayswarm-a"), ["output", "remove", "displayswarm-a"]);
        let mode = Mode { width: 1080, height: 2400, refresh_mhz: 60_000 };
        assert_eq!(monitor_args("d", mode, 1920, 0, 225), ["keyword", "monitor", "d,1080x2400@60,1920x0,2.25"]);
        assert!(check_reply("ok\n").is_ok());
        assert!(check_reply("invalid command").unwrap_err().contains("invalid command"));
    }
}
