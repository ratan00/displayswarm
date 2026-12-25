//! Sway's outputs through `swaymsg`: parsing `-t get_outputs` and building the
//! commands. Running them, and the lifetime of the phone's output, is
//! [`crate::display::wlroots`].

use crate::display::wlroots::WlrOutput;
use crate::display::model::Mode;
use crate::display::virtual_monitor::hz_text;
use crate::display::OutputRegion;
use serde_json::Value;

pub const PROGRAM: &str = "swaymsg";

/// `swaymsg -r -t get_outputs`.
pub fn list_args() -> Vec<String> {
    ["-r", "-t", "get_outputs"].map(String::from).to_vec()
}

/// A sway command. The `--` keeps swaymsg from reading `--custom` as its own
/// option.
fn command(words: &[&str]) -> Vec<String> {
    ["-r", "--"].iter().chain(words).map(|s| s.to_string()).collect()
}

/// Adds a headless output; sway picks its name (`HEADLESS-n`).
pub fn create_args() -> Vec<String> {
    command(&["create_output"])
}

/// Only virtual outputs can be unplugged; sway refuses a real connector.
pub fn remove_args(name: &str) -> Vec<String> {
    command(&["output", name, "unplug"])
}

pub fn enable_args(name: &str) -> Vec<String> {
    command(&["output", name, "enable"])
}

pub fn mode_args(name: &str, mode: Mode) -> Vec<String> {
    let mode = format!("{}x{}@{}Hz", mode.width, mode.height, hz_text(mode.refresh_mhz));
    command(&["output", name, "mode", "--custom", &mode])
}

pub fn position_args(name: &str, x: i32, y: i32) -> Vec<String> {
    command(&["output", name, "position", &x.to_string(), &y.to_string()])
}

pub fn scale_args(name: &str, percent: u32) -> Vec<String> {
    command(&["output", name, "scale", &(percent as f64 / 100.0).to_string()])
}

/// The outputs in `swaymsg -t get_outputs`. A disabled output has no region.
pub fn parse_outputs(json: &str) -> Result<Vec<WlrOutput>, String> {
    let value: Value = serde_json::from_str(json).map_err(|e| format!("unreadable swaymsg output list: {e}"))?;
    let list = value.as_array().ok_or("swaymsg did not return a list of outputs")?;
    Ok(list
        .iter()
        .filter_map(|o| {
            let name = o.get("name")?.as_str()?.to_string();
            let enabled = o.get("active").and_then(Value::as_bool).unwrap_or(false);
            let int = |v: &Value, k: &str| v.get(k).and_then(Value::as_i64).unwrap_or(0);
            let region = o.get("rect").filter(|_| enabled).map(|r| OutputRegion {
                x: int(r, "x") as i32,
                y: int(r, "y") as i32,
                width: int(r, "width").max(0) as u32,
                height: int(r, "height").max(0) as u32,
            });
            let mode = o.get("current_mode").filter(|_| enabled).map(|m| Mode {
                width: int(m, "width").max(0) as u32,
                height: int(m, "height").max(0) as u32,
                // Already millihertz; headless outputs report 0.
                refresh_mhz: int(m, "refresh").max(0) as u32,
            });
            let scale = o.get("scale").and_then(Value::as_f64).filter(|s| *s > 0.0).unwrap_or(1.0);
            Some(WlrOutput { name, enabled, region, mode, scale, mirror_of: None })
        })
        .collect())
}

/// `swaymsg` reports a failed command as `[{"success": false, "error": ...}]`.
pub fn check_reply(reply: &str) -> Result<(), String> {
    let value: Value = serde_json::from_str(reply).map_err(|e| format!("unreadable swaymsg reply: {e}"))?;
    let failed = value.as_array().into_iter().flatten().find(|r| r.get("success") != Some(&Value::Bool(true)));
    match failed {
        None => Ok(()),
        Some(r) => Err(r.get("error").and_then(Value::as_str).unwrap_or("sway refused the command").to_string()),
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    /// Trimmed `swaymsg -t get_outputs` from sway 1.9: a panel, a headless
    /// output at 225% and a disabled one.
    pub(crate) const OUTPUTS: &str = r#"[
      {"type":"output","name":"eDP-1","active":true,"scale":1.0,"transform":"normal",
       "rect":{"x":0,"y":0,"width":1920,"height":1080},
       "current_mode":{"width":1920,"height":1080,"refresh":60000}},
      {"type":"output","name":"HEADLESS-2","active":true,"scale":2.25,"transform":"normal",
       "rect":{"x":1920,"y":0,"width":480,"height":1067},
       "current_mode":{"width":1080,"height":2400,"refresh":0}},
      {"type":"output","name":"HDMI-A-1","active":false,
       "rect":{"x":0,"y":0,"width":0,"height":0}}
    ]"#;

    #[test]
    fn parses_names_regions_modes_and_scale() {
        let o = parse_outputs(OUTPUTS).unwrap();
        assert_eq!(o.iter().map(|o| o.name.as_str()).collect::<Vec<_>>(), ["eDP-1", "HEADLESS-2", "HDMI-A-1"]);
        assert_eq!(o[1].region, Some(OutputRegion { x: 1920, y: 0, width: 480, height: 1067 }));
        assert_eq!(o[1].mode, Some(Mode { width: 1080, height: 2400, refresh_mhz: 0 }));
        assert_eq!(o[1].scale, 2.25);
        assert!(!o[2].enabled && o[2].region.is_none() && o[2].mode.is_none());
        assert!(parse_outputs("{}").is_err() && parse_outputs("nonsense").is_err());
    }

    #[test]
    fn builds_the_commands() {
        assert_eq!(create_args(), ["-r", "--", "create_output"]);
        assert_eq!(remove_args("HEADLESS-2"), ["-r", "--", "output", "HEADLESS-2", "unplug"]);
        let mode = Mode { width: 1080, height: 2400, refresh_mhz: 59_940 };
        assert_eq!(mode_args("HEADLESS-2", mode), ["-r", "--", "output", "HEADLESS-2", "mode", "--custom", "1080x2400@59.94Hz"]);
        assert_eq!(position_args("H", -1280, 0), ["-r", "--", "output", "H", "position", "-1280", "0"]);
        assert_eq!(scale_args("H", 225), ["-r", "--", "output", "H", "scale", "2.25"]);
    }

    #[test]
    fn a_refused_command_carries_sways_error() {
        assert!(check_reply(r#"[{"success": true}]"#).is_ok());
        let why = check_reply(r#"[{"success":false,"parse_error":true,"error":"Cannot unplug unknown output HEADLESS-9"}]"#);
        assert_eq!(why.unwrap_err(), "Cannot unplug unknown output HEADLESS-9");
    }
}
