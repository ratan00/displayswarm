//! The phone's virtual monitor on Sway and Hyprland: a headless output made
//! over the compositor's IPC, sized to the phone, and removed again.
//!
//! The two differ only in the tool and its words ([`super::backends::sway`],
//! [`super::backends::hyprland`]); the lifetime rules are the same and live
//! here.
//!
//! # Only our own outputs are ever removed
//!
//! Every output the host makes is journaled to
//! `<state dir>/displayswarm/wlr-virtual/`, with the compositor instance it was
//! made in, and [`recover_leftovers`] (run at startup) removes exactly those.
//! The instance matters: Sway numbers headless outputs per run, so after a
//! restart `HEADLESS-2` can be one the user made. Hyprland outputs get a name
//! of our own and are journaled before they are created; Sway only tells the
//! name afterwards, so a crash between the two can leave one output behind.

use super::backend::{bounds_of, LayoutBackend, LayoutEvents, PollEvents};
use super::backends::{hyprland, sway};
use super::model::{Desktop, Layout, LayoutCaps, LayoutOp, Mode, Output};
use super::{DisplayError, OutputRegion};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const JOURNAL_HEADER: &str = "displayswarm-wlr-virtual 1";
/// Hyprland outputs the host names start with this.
const NAME_PREFIX: &str = "displayswarm-";
/// How long a new or reconfigured output may take to show up as asked.
const SETTLE: Duration = Duration::from_secs(2);
const POLL: Duration = Duration::from_millis(500);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Compositor {
    Sway,
    Hyprland,
}

impl Compositor {
    pub fn of(desktop: Desktop) -> Option<Self> {
        match desktop {
            Desktop::Sway => Some(Compositor::Sway),
            Desktop::Hyprland => Some(Compositor::Hyprland),
            _ => None,
        }
    }

    fn id(self) -> &'static str {
        match self {
            Compositor::Sway => "sway",
            Compositor::Hyprland => "hyprland",
        }
    }

    /// The variable that names the running compositor instance.
    fn instance_var(self) -> &'static str {
        match self {
            Compositor::Sway => "SWAYSOCK",
            Compositor::Hyprland => "HYPRLAND_INSTANCE_SIGNATURE",
        }
    }

    fn program(self) -> &'static str {
        match self {
            Compositor::Sway => sway::PROGRAM,
            Compositor::Hyprland => hyprland::PROGRAM,
        }
    }
}

/// One output as the compositor reports it.
#[derive(Debug, Clone, PartialEq)]
pub struct WlrOutput {
    pub name: String,
    pub enabled: bool,
    /// Logical pixels; `None` while disabled.
    pub region: Option<OutputRegion>,
    /// The video mode in physical pixels; `None` while disabled.
    pub mode: Option<Mode>,
    pub scale: f64,
    pub mirror_of: Option<String>,
}

/// Runs the compositor's tool and returns what it printed; faked in tests.
pub trait Ipc: Send + Sync {
    fn run(&self, program: &str, args: &[String]) -> Result<String, String>;
}

/// The real tools.
pub struct Cli;

impl Ipc for Cli {
    fn run(&self, program: &str, args: &[String]) -> Result<String, String> {
        let out = std::process::Command::new(program).args(args).output().map_err(|e| match e.kind() {
            std::io::ErrorKind::NotFound => format!("the {program} tool is not installed"),
            _ => format!("cannot run {program}: {e}"),
        })?;
        let stdout = String::from_utf8_lossy(&out.stdout).into_owned();
        if out.status.success() {
            return Ok(stdout);
        }
        let stderr = String::from_utf8_lossy(&out.stderr);
        Err(format!("{program} failed ({}): {} {}", out.status, stderr.trim(), stdout.trim()))
    }
}

/// One running compositor, and where its outputs are journaled.
#[derive(Clone)]
pub struct Session {
    compositor: Compositor,
    instance: String,
    journal_dir: PathBuf,
    ipc: Arc<dyn Ipc>,
}

impl Session {
    pub fn new(compositor: Compositor, instance: String, journal_dir: PathBuf, ipc: Arc<dyn Ipc>) -> Self {
        Session { compositor, instance, journal_dir, ipc }
    }

    /// The compositor of this process's session, if its IPC variable is set (a
    /// service started outside the session may not have it).
    pub fn current(compositor: Compositor) -> Result<Self, String> {
        let var = compositor.instance_var();
        let instance = std::env::var(var).ok().filter(|s| !s.is_empty()).ok_or_else(|| {
            format!("{var} is not set, so {} cannot reach the compositor", compositor.program())
        })?;
        Ok(Session::new(compositor, instance, journal_dir(), Arc::new(Cli)))
    }

    fn run(&self, args: &[String]) -> Result<String, String> {
        self.ipc.run(self.compositor.program(), args)
    }

    /// Runs a command that changes something and checks the reply.
    fn command(&self, args: &[String]) -> Result<(), String> {
        let reply = self.run(args)?;
        match self.compositor {
            Compositor::Sway => sway::check_reply(&reply),
            Compositor::Hyprland => hyprland::check_reply(&reply),
        }
    }

    pub fn outputs(&self) -> Result<Vec<WlrOutput>, String> {
        match self.compositor {
            Compositor::Sway => sway::parse_outputs(&self.run(&sway::list_args())?),
            Compositor::Hyprland => hyprland::parse_outputs(&self.run(&hyprland::list_args())?),
        }
    }

    fn find(&self, name: &str) -> Result<Option<WlrOutput>, String> {
        Ok(self.outputs()?.into_iter().find(|o| o.name == name))
    }

    fn remove(&self, name: &str) -> Result<(), String> {
        self.command(&match self.compositor {
            Compositor::Sway => sway::remove_args(name),
            Compositor::Hyprland => hyprland::remove_args(name),
        })
    }

    /// Sets mode, position and scale of `name`.
    fn configure(&self, name: &str, mode: Mode, x: i32, y: i32, percent: u32) -> Result<(), String> {
        match self.compositor {
            Compositor::Sway => {
                self.command(&sway::mode_args(name, mode))?;
                self.command(&sway::scale_args(name, percent))?;
                self.command(&sway::position_args(name, x, y))?;
                self.command(&sway::enable_args(name))
            }
            Compositor::Hyprland => self.command(&hyprland::monitor_args(name, mode, x, y, percent)),
        }
    }

    /// Creates an output and returns its name, journaled.
    fn add_output(&self, device_id: &str) -> Result<(String, PathBuf), String> {
        let before: Vec<String> = self.outputs()?.into_iter().map(|o| o.name).collect();
        match self.compositor {
            Compositor::Hyprland => {
                let base = format!("{NAME_PREFIX}{}", device_tag(device_id));
                // A name already in use is not ours to take over.
                let name = std::iter::once(base.clone())
                    .chain((2..).map(|n| format!("{base}-{n}")))
                    .find(|n| !before.contains(n))
                    .expect("endless candidates");
                let journal = self.write_journal(&name)?;
                if let Err(e) = self.command(&hyprland::create_args(&name)) {
                    let _ = fs::remove_file(&journal);
                    return Err(e);
                }
                Ok((name, journal))
            }
            Compositor::Sway => {
                self.command(&sway::create_args()).map_err(|e| {
                    format!("sway could not create a headless output (it needs wlroots' headless backend): {e}")
                })?;
                let fresh: Vec<String> = wait_for(|| {
                    let fresh: Vec<String> = self
                        .outputs()?
                        .into_iter()
                        .map(|o| o.name)
                        .filter(|n| !before.contains(n))
                        .collect();
                    Ok((!fresh.is_empty()).then_some(fresh))
                })?
                .ok_or("sway accepted create_output but no new output appeared")?;
                // More than one new output: someone else made one at the same
                // moment, and nothing says which is ours, so neither is touched.
                let [name] = fresh.as_slice() else {
                    return Err(format!("several outputs appeared at once ({fresh:?}); not touching any of them"));
                };
                if !name.starts_with("HEADLESS-") {
                    return Err(format!("sway created {name}, which is not a headless output"));
                }
                match self.write_journal(name) {
                    Ok(journal) => Ok((name.clone(), journal)),
                    Err(e) => {
                        let _ = self.remove(name);
                        Err(e)
                    }
                }
            }
        }
    }

    fn write_journal(&self, name: &str) -> Result<PathBuf, String> {
        let pid = std::process::id();
        let path = self.journal_dir.join(format!("{pid}-{name}"));
        let text = format!(
            "{JOURNAL_HEADER}\ncompositor {}\ninstance {}\npid {pid}\noutput {name}\n",
            self.compositor.id(),
            self.instance
        );
        let write = || -> std::io::Result<()> {
            fs::create_dir_all(&self.journal_dir)?;
            let tmp = path.with_extension("tmp");
            fs::write(&tmp, &text)?;
            fs::rename(&tmp, &path)
        };
        write().map_err(|e| format!("journal {}: {e}", path.display()))?;
        Ok(path)
    }

    /// Removes the outputs earlier runs journaled in this compositor instance.
    pub fn recover_leftovers(&self) {
        for entry in fs::read_dir(&self.journal_dir).into_iter().flatten().flatten() {
            let path = entry.path();
            let Some(journal) = fs::read_to_string(&path).ok().and_then(|t| Journal::parse(&t)) else { continue };
            if journal.compositor != self.compositor.id() || journal.instance != self.instance {
                // Another instance's. Once it is gone, so are its outputs.
                if !instance_alive(&journal.compositor, &journal.instance) {
                    let _ = fs::remove_file(&path);
                }
                continue;
            }
            // Not a leftover: a second copy of the host shows it, or this one
            // still does (the server was stopped and started again).
            let in_use_here = journal.pid == std::process::id() && owners().iter().any(|(o, _)| o == &journal.output);
            if in_use_here || another_host_is_running(journal.pid) {
                continue;
            }
            match self.find(&journal.output) {
                Ok(Some(_)) => {
                    log::warn!("Removing the virtual monitor {} a previous run left behind", journal.output);
                    if let Err(e) = self.remove(&journal.output) {
                        log::warn!("Could not remove {}: {e}", journal.output);
                        continue;
                    }
                }
                Ok(None) => {}
                Err(e) => {
                    log::warn!("Cannot check for leftover virtual monitors: {e}");
                    return;
                }
            }
            let _ = fs::remove_file(&path);
        }
    }
}

/// Repeats `look` until it finds something or [`SETTLE`] is over.
fn wait_for<T>(mut look: impl FnMut() -> Result<Option<T>, String>) -> Result<Option<T>, String> {
    let deadline = Instant::now() + SETTLE;
    loop {
        let found = look()?;
        if found.is_some() || Instant::now() >= deadline {
            return Ok(found);
        }
        std::thread::sleep(Duration::from_millis(50));
    }
}

struct Journal {
    compositor: String,
    instance: String,
    pid: u32,
    output: String,
}

impl Journal {
    fn parse(text: &str) -> Option<Journal> {
        let mut lines = text.lines();
        (lines.next()? == JOURNAL_HEADER).then_some(())?;
        let mut field = |key: &str| lines.next()?.strip_prefix(key)?.strip_prefix(' ').map(str::to_string);
        Some(Journal {
            compositor: field("compositor")?,
            instance: field("instance")?,
            pid: field("pid")?.parse().ok()?,
            output: field("output")?,
        })
    }
}

/// Whether the compositor instance in a journal still runs.
fn instance_alive(compositor: &str, instance: &str) -> bool {
    match compositor {
        "sway" => Path::new(instance).exists(),
        "hyprland" => std::env::var_os("XDG_RUNTIME_DIR")
            .is_some_and(|dir| Path::new(&dir).join("hypr").join(instance).exists()),
        _ => true,
    }
}

/// Whether `pid` is a second copy of this program, whose output is in use.
fn another_host_is_running(pid: u32) -> bool {
    let comm = |p: &str| fs::read_to_string(format!("/proc/{p}/comm")).ok();
    pid != std::process::id() && comm(&pid.to_string()).is_some_and(|c| Some(c) == comm("self"))
}

fn journal_dir() -> PathBuf {
    let base = match std::env::var_os("XDG_STATE_HOME").filter(|s| !s.is_empty()) {
        Some(x) => PathBuf::from(x),
        None => PathBuf::from(std::env::var_os("HOME").unwrap_or_default()).join(".local/state"),
    };
    base.join("displayswarm").join("wlr-virtual")
}

fn device_tag(device_id: &str) -> String {
    let tag: String = device_id.chars().filter(|c| c.is_ascii_alphanumeric()).take(8).collect();
    if tag.is_empty() { "phone".into() } else { tag.to_ascii_lowercase() }
}

/// Outputs the host has made, and for which device, so the layout watcher can
/// recognise the phone's output by name.
static OWNERS: Mutex<Vec<(String, String)>> = Mutex::new(Vec::new());
/// Sway's new output is found by comparing before and after, so two sessions
/// must not create at the same time.
static CREATING: Mutex<()> = Mutex::new(());

fn owners() -> std::sync::MutexGuard<'static, Vec<(String, String)>> {
    OWNERS.lock().unwrap_or_else(|e| e.into_inner())
}

/// Whether `output` is the virtual monitor this process made for `device_id`.
pub fn is_owned_by(output: &str, device_id: &str) -> bool {
    owners().iter().any(|(o, d)| o == output && d == device_id)
}

/// Startup cleanup in this session's compositor, if it is one of these.
pub fn recover_leftovers() {
    let Some(compositor) = Compositor::of(super::env::current_desktop()) else { return };
    if let Ok(session) = Session::current(compositor) {
        session.recover_leftovers();
    }
}

/// A headless output showing at the phone's size; dropping it removes it.
pub struct VirtualOutput {
    session: Session,
    name: String,
    journal: PathBuf,
    region: OutputRegion,
}

impl VirtualOutput {
    /// Creates the phone's monitor right of the others. `percent` is the
    /// desktop scale. Blocking (a few tool runs).
    pub fn create(session: Session, device_id: &str, mode: Mode, percent: u32) -> Result<Self, DisplayError> {
        let io = |detail: String| DisplayError::Io { context: "create the virtual monitor".into(), detail };
        let _creating = CREATING.lock().unwrap_or_else(|e| e.into_inner());
        let (name, journal) = session.add_output(device_id).map_err(io)?;
        owners().push((name.clone(), device_id.to_string()));
        // From here on the guard's drop removes the output.
        let mut guard = VirtualOutput { session, name, journal, region: OutputRegion { x: 0, y: 0, width: 0, height: 0 } };
        guard.region = guard.set_up(mode, percent).map_err(io)?;
        log::info!("Virtual monitor {} at {:?}", guard.name, guard.region);
        Ok(guard)
    }

    fn set_up(&self, mode: Mode, percent: u32) -> Result<OutputRegion, String> {
        let name = &self.name;
        let outputs = wait_for(|| {
            let outputs = self.session.outputs()?;
            Ok(outputs.iter().any(|o| &o.name == name).then_some(outputs))
        })?
        .ok_or_else(|| format!("{name} did not appear"))?;
        let x = outputs
            .iter()
            .filter(|o| &o.name != name)
            .filter_map(|o| o.region)
            .map(|r| r.x + r.width as i32)
            .max()
            .unwrap_or(0);
        self.session.configure(name, mode, x, 0, percent)?;
        wait_for(|| {
            let shown = self.session.find(name)?;
            Ok(shown
                .filter(|o| o.mode.is_some_and(|m| (m.width, m.height) == (mode.width, mode.height)))
                .and_then(|o| o.region))
        })?
        .ok_or_else(|| format!("{name} did not come up at {}x{}", mode.width, mode.height))
    }

    pub fn name(&self) -> &str {
        &self.name
    }

    pub fn region(&self) -> OutputRegion {
        self.region
    }
}

impl Drop for VirtualOutput {
    fn drop(&mut self) {
        match self.session.remove(&self.name) {
            Ok(()) => {
                let _ = fs::remove_file(&self.journal);
            }
            // Already gone is as good as removed; anything else stays
            // journaled for the next start.
            Err(e) => match self.session.find(&self.name) {
                Ok(None) => {
                    let _ = fs::remove_file(&self.journal);
                }
                _ => log::warn!("Could not remove the virtual monitor {}: {e}", self.name),
            },
        }
        owners().retain(|(o, _)| o != &self.name);
    }
}

/// The layout of a Sway or Hyprland session, behind [`LayoutBackend`]. Neither
/// signals changes through these tools, so [`LayoutBackend::events`] polls.
pub struct WlrLayout(pub Session);

fn layout_of(outputs: Vec<WlrOutput>) -> Layout {
    let outputs = outputs
        .into_iter()
        .map(|o| Output {
            builtin: ["eDP", "LVDS", "DSI"].iter().any(|p| o.name.starts_with(p)),
            name: o.name,
            region: o.region,
            enabled: o.enabled,
            mirror_of: o.mirror_of,
            primary: false,
            mode: o.mode,
        })
        .collect();
    Layout { outputs }
}

impl LayoutBackend for WlrLayout {
    fn kind(&self) -> &'static str {
        self.0.compositor.id()
    }

    fn caps(&self) -> LayoutCaps {
        LayoutCaps { mirror: false, primary: false, ..LayoutCaps::ALL }
    }

    fn snapshot(&self) -> Result<Layout, DisplayError> {
        self.0
            .outputs()
            .map(layout_of)
            .map_err(|detail| DisplayError::Io { context: "read the monitor layout".into(), detail })
    }

    fn apply(&self, ops: &[LayoutOp]) -> Result<(), DisplayError> {
        let io = |detail: String| DisplayError::Io { context: "change the monitor layout".into(), detail };
        for op in ops {
            let name = match op {
                LayoutOp::SetPrimary { .. } => {
                    return Err(DisplayError::Unsupported { what: "setting a primary monitor".into() })
                }
                LayoutOp::Enable { name }
                | LayoutOp::MirrorNone { name }
                | LayoutOp::Move { name, .. }
                | LayoutOp::SetMode { name, .. }
                | LayoutOp::SetScale { name, .. } => name,
            };
            let now = self.0.find(name).map_err(io)?.ok_or_else(|| io(format!("{name} is not in the layout")))?;
            match self.0.compositor {
                Compositor::Sway => match op {
                    LayoutOp::Enable { .. } => self.0.command(&sway::enable_args(name)),
                    LayoutOp::Move { x, y, .. } => self.0.command(&sway::position_args(name, *x, *y)),
                    LayoutOp::SetMode { mode, .. } => self.0.command(&sway::mode_args(name, *mode)),
                    LayoutOp::SetScale { percent, .. } => self.0.command(&sway::scale_args(name, *percent)),
                    // Sway has no mirroring to undo.
                    LayoutOp::MirrorNone { .. } | LayoutOp::SetPrimary { .. } => Ok(()),
                },
                // One rule carries everything; a disabled monitor has nothing
                // to restate, so it gets Hyprland's own choices.
                Compositor::Hyprland => match now.mode {
                    None => self.0.command(&["keyword", "monitor", &format!("{name},preferred,auto,1")].map(String::from)),
                    Some(mut mode) => {
                        let (mut x, mut y) = now.region.map_or((0, 0), |r| (r.x, r.y));
                        let mut percent = (now.scale * 100.0).round() as u32;
                        match op {
                            LayoutOp::Move { x: nx, y: ny, .. } => (x, y) = (*nx, *ny),
                            LayoutOp::SetMode { mode: m, .. } => mode = *m,
                            LayoutOp::SetScale { percent: p, .. } => percent = *p,
                            _ => {}
                        }
                        self.0.command(&hyprland::monitor_args(name, mode, x, y, percent))
                    }
                },
            }
            .map_err(io)?;
        }
        Ok(())
    }

    fn events(&self) -> Option<Box<dyn LayoutEvents>> {
        let session = self.0.clone();
        Some(Box::new(PollEvents::new(Box::new(move || session.outputs().ok().map(layout_of)), POLL)))
    }

    fn desktop_bounds(&self) -> Option<OutputRegion> {
        bounds_of(&self.snapshot().ok()?)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Name, mode width and height, x, scale.
    type Fake = (String, u32, u32, i32, f64);

    /// A compositor in memory: a list of outputs that the commands edit, in the
    /// JSON of the real tool.
    #[derive(Default)]
    struct FakeWm {
        outputs: Mutex<Vec<Fake>>,
        calls: Mutex<Vec<String>>,
        refuse_mode: bool,
    }

    impl FakeWm {
        fn with_panel() -> Arc<Self> {
            let wm = FakeWm::default();
            wm.outputs.lock().unwrap().push(("eDP-1".into(), 1920, 1080, 0, 1.0));
            Arc::new(wm)
        }

        fn names(&self) -> Vec<String> {
            self.outputs.lock().unwrap().iter().map(|o| o.0.clone()).collect()
        }

        fn sway_json(&self) -> String {
            let list: Vec<String> = self
                .outputs
                .lock()
                .unwrap()
                .iter()
                .map(|(n, w, h, x, s)| {
                    format!(
                        r#"{{"name":"{n}","active":true,"scale":{s},"rect":{{"x":{x},"y":0,"width":{},"height":{}}},
                            "current_mode":{{"width":{w},"height":{h},"refresh":0}}}}"#,
                        (*w as f64 / s).round(),
                        (*h as f64 / s).round()
                    )
                })
                .collect();
            format!("[{}]", list.join(","))
        }

        fn hyprland_json(&self) -> String {
            let list: Vec<String> = self
                .outputs
                .lock()
                .unwrap()
                .iter()
                .map(|(n, w, h, x, s)| {
                    format!(r#"{{"name":"{n}","width":{w},"height":{h},"x":{x},"y":0,"scale":{s},"refreshRate":60.0}}"#)
                })
                .collect();
            format!("[{}]", list.join(","))
        }
    }

    impl Ipc for FakeWm {
        fn run(&self, program: &str, args: &[String]) -> Result<String, String> {
            let line = args.join(" ");
            self.calls.lock().unwrap().push(format!("{program} {line}"));
            let words: Vec<&str> = args.iter().map(String::as_str).collect();
            let edit = |name: &str, f: &dyn Fn(&mut Fake)| {
                if let Some(o) = self.outputs.lock().unwrap().iter_mut().find(|o| o.0 == name) {
                    f(o);
                }
            };
            let size = |s: &str| {
                let (w, rest) = s.split_once('x').unwrap();
                (w.parse::<u32>().unwrap(), rest.split('@').next().unwrap().parse::<u32>().unwrap())
            };
            let ok = r#"[{"success": true}]"#.to_string();
            match words.as_slice() {
                ["-r", "-t", "get_outputs"] => return Ok(self.sway_json()),
                ["-j", "monitors", "all"] => return Ok(self.hyprland_json()),
                ["-r", "--", "create_output"] => {
                    let n = self.outputs.lock().unwrap().len() + 1;
                    self.outputs.lock().unwrap().push((format!("HEADLESS-{n}"), 1280, 720, 1920, 1.0));
                }
                ["-r", "--", "output", name, "unplug"] => self.outputs.lock().unwrap().retain(|o| o.0 != *name),
                ["-r", "--", "output", name, "mode", "--custom", mode] => {
                    if !self.refuse_mode {
                        let (w, h) = size(mode);
                        edit(name, &|o| (o.1, o.2) = (w, h));
                    }
                }
                ["-r", "--", "output", name, "scale", s] => edit(name, &|o| o.4 = s.parse().unwrap()),
                ["-r", "--", "output", name, "position", x, _] => edit(name, &|o| o.3 = x.parse().unwrap()),
                ["-r", "--", "output", _, "enable"] => {}
                ["output", "create", "headless", name] => {
                    self.outputs.lock().unwrap().push((name.to_string(), 1920, 1080, 1920, 1.0));
                    return Ok("ok".into());
                }
                ["output", "remove", name] => {
                    self.outputs.lock().unwrap().retain(|o| o.0 != *name);
                    return Ok("ok".into());
                }
                ["keyword", "monitor", rule] => {
                    let f: Vec<&str> = rule.split(',').collect();
                    let (w, h) = size(f[1]);
                    let x: i32 = f[2].split('x').next().unwrap().parse().unwrap();
                    edit(f[0], &|o| *o = (o.0.clone(), w, h, x, f[3].parse().unwrap()));
                    return Ok("ok".into());
                }
                _ => return Err(format!("unexpected command: {line}")),
            }
            Ok(ok)
        }
    }

    const MODE: Mode = Mode { width: 1080, height: 2400, refresh_mhz: 60_000 };

    fn session(compositor: Compositor, wm: &Arc<FakeWm>, dir: &Path) -> Session {
        Session::new(compositor, "test-instance".into(), dir.to_path_buf(), wm.clone())
    }

    fn scratch(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("displayswarm-wlr-{tag}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        dir
    }

    fn journals(dir: &Path) -> usize {
        fs::read_dir(dir).map_or(0, |d| d.count())
    }

    #[test]
    fn an_output_is_created_configured_and_removed() {
        for (compositor, device, name) in [
            (Compositor::Sway, "11111111-aaaa", "HEADLESS-2"),
            (Compositor::Hyprland, "22222222-bbbb", "displayswarm-22222222"),
        ] {
            let (wm, dir) = (FakeWm::with_panel(), scratch(compositor.id()));
            let out = VirtualOutput::create(session(compositor, &wm, &dir), device, MODE, 200).unwrap();
            assert_eq!(out.name(), name);
            assert_eq!(out.region(), OutputRegion { x: 1920, y: 0, width: 540, height: 1200 });
            assert!(is_owned_by(name, device));
            assert_eq!(journals(&dir), 1);
            drop(out);
            assert_eq!(wm.names(), ["eDP-1"]);
            assert!(!is_owned_by(name, device));
            assert_eq!(journals(&dir), 0);
            let _ = fs::remove_dir_all(dir);
        }
    }

    #[test]
    fn a_mode_that_does_not_take_removes_the_output_again() {
        let (wm, dir) = (FakeWm::with_panel(), scratch("refuse"));
        let wm = Arc::new(FakeWm { refuse_mode: true, outputs: Mutex::new(wm.outputs.lock().unwrap().clone()), ..FakeWm::default() });
        let err = VirtualOutput::create(session(Compositor::Sway, &wm, &dir), "33333333", MODE, 100).err().unwrap();
        assert!(err.summary().contains("1080x2400"), "{err}");
        assert_eq!(wm.names(), ["eDP-1"]);
        assert_eq!(journals(&dir), 0);
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn a_taken_name_is_left_alone() {
        let (wm, dir) = (FakeWm::with_panel(), scratch("taken"));
        wm.outputs.lock().unwrap().push(("displayswarm-44444444".into(), 800, 600, 1920, 1.0));
        let out = VirtualOutput::create(session(Compositor::Hyprland, &wm, &dir), "44444444", MODE, 100).unwrap();
        assert_eq!(out.name(), "displayswarm-44444444-2");
        drop(out);
        assert_eq!(wm.names(), ["eDP-1", "displayswarm-44444444"]);
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn recovery_removes_only_journaled_outputs_of_this_instance() {
        let (wm, dir) = (FakeWm::with_panel(), scratch("recover"));
        for n in ["HEADLESS-2", "HEADLESS-3"] {
            wm.outputs.lock().unwrap().push((n.into(), 1280, 720, 1920, 1.0));
        }
        fs::create_dir_all(&dir).unwrap();
        // A dead process's journal for HEADLESS-3; one from a compositor run
        // that is over naming the user's HEADLESS-2; a foreign file.
        let journal = |instance: &str, output: &str| {
            format!("{JOURNAL_HEADER}\ncompositor sway\ninstance {instance}\npid 4294967294\noutput {output}\n")
        };
        fs::write(dir.join("a"), journal("test-instance", "HEADLESS-3")).unwrap();
        fs::write(dir.join("b"), journal("/nonexistent/sway.sock", "HEADLESS-2")).unwrap();
        fs::write(dir.join("c"), "something else\noutput eDP-1\n").unwrap();
        session(Compositor::Sway, &wm, &dir).recover_leftovers();
        assert_eq!(wm.names(), ["eDP-1", "HEADLESS-2"]);
        assert_eq!(journals(&dir), 1, "only the foreign file is left");
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn the_layout_backend_applies_changes_with_each_tool() {
        for (compositor, expected) in [
            (Compositor::Sway, "swaymsg -r -- output eDP-1 position 10 0"),
            (Compositor::Hyprland, "hyprctl keyword monitor eDP-1,1920x1080@60,10x0,1"),
        ] {
            let wm = FakeWm::with_panel();
            let layout = WlrLayout(session(compositor, &wm, Path::new("/nonexistent")));
            assert!(layout.snapshot().unwrap().output("eDP-1").unwrap().builtin);
            layout.apply(&[LayoutOp::Move { name: "eDP-1".into(), x: 10, y: 0 }]).unwrap();
            assert_eq!(wm.calls.lock().unwrap().last().unwrap(), expected);
            assert!(layout.apply(&[LayoutOp::SetPrimary { name: "eDP-1".into() }]).is_err());
        }
    }

    /// Creates, configures, lists and removes a real output in a *headless*
    /// Sway, captures a frame of it, and checks crash recovery. It refuses to
    /// run against a session with any real monitor. Run with
    /// `DISPLAYSWARM_LIVE_SWAY=1 cargo test --lib -- --ignored --nocapture live_headless_sway`
    /// with `SWAYSOCK`, `WAYLAND_DISPLAY` and `XDG_RUNTIME_DIR` pointing at it.
    #[test]
    #[ignore]
    fn live_headless_sway() {
        if std::env::var_os("DISPLAYSWARM_LIVE_SWAY").is_none() {
            eprintln!("skipped: set DISPLAYSWARM_LIVE_SWAY=1 (it changes the sway session it reaches)");
            return;
        }
        let dir = scratch("live");
        let mut s = Session::current(Compositor::Sway).unwrap();
        s.journal_dir = dir.clone();
        let before = s.outputs().unwrap();
        assert!(before.iter().all(|o| o.name.starts_with("HEADLESS-")), "not a headless sway: {before:?}");

        let out = VirtualOutput::create(s.clone(), "live-test", MODE, 200).unwrap();
        let name = out.name().to_string();
        let shown = s.find(&name).unwrap().unwrap();
        eprintln!("created {shown:?}");
        assert_eq!(shown.region, Some(out.region()));
        assert_eq!((out.region().width, out.region().height), (540, 1200));
        assert_eq!(shown.scale, 2.0);

        crate::capture::wlr::probe().unwrap();
        let mut capture = crate::capture::wlr::Screencopy::start(&name).unwrap();
        let frame = capture.next(Duration::from_secs(5)).unwrap().expect("a frame");
        eprintln!("captured {}x{} {:?}, {} bytes", frame.width, frame.height, frame.format, frame.data.len());
        assert_eq!((frame.width, frame.height), (1080, 2400));
        drop(capture);

        drop(out);
        assert_eq!(s.outputs().unwrap().len(), before.len(), "removed on drop");

        // A crash: the guard never drops, the journal stays.
        let leaked = VirtualOutput::create(s.clone(), "live-test", MODE, 100).unwrap();
        let name = leaked.name().to_string();
        std::mem::forget(leaked);
        s.recover_leftovers();
        assert!(s.find(&name).unwrap().is_some(), "still in use, so left alone");
        // As a new process would see it.
        owners().retain(|(o, _)| o != &name);
        s.recover_leftovers();
        assert!(s.find(&name).unwrap().is_none(), "removed by recovery");
        assert_eq!(journals(&dir), 0);
        let _ = fs::remove_dir_all(dir);
    }
}
