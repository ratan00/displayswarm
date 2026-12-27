//! `displayswarm-hostd`: the DisplaySwarm background daemon.
//!
//! Runs the server, the USB watcher and every session, serves the UI over a
//! Unix socket (`$XDG_RUNTIME_DIR/displayswarm/hostd.sock`) and owns the tray icon.
//! Normally started by the systemd user unit or on demand by the UI.
//!
//! Options: `--socket PATH`, `--no-tray`, `--no-server` (do not start the
//! server until asked), `--pair-qr` (print a pairing code from the daemon that is
//! already running, for a PC without a screen to click on),
//! `--install-usb-driver` / `--uninstall-usb-driver` (Windows: the WinUSB driver
//! for the phone's accessory mode, elevated), `--install-display-driver` /
//! `--uninstall-display-driver` (Windows: the driver behind Extend), `--help`.

// A background program on Windows: no console window (it logs to a file there,
// see `logging::init`). Run from a terminal it re-attaches to that console.
#![cfg_attr(windows, windows_subsystem = "windows")]

use displayswarm_host::daemon::{self, logging, DaemonOptions};
use displayswarm_host::ipc::{default_socket_path, transport_at, IpcClient, Request, Response};

/// Asks the running daemon for a one-time pairing code and prints it.
fn print_pairing_code(socket: std::path::PathBuf) -> Result<(), String> {
    let runtime = tokio::runtime::Builder::new_multi_thread().enable_all().build().map_err(|e| e.to_string())?;
    let reply = runtime.block_on(async {
        let (client, _events) = IpcClient::connect(&*transport_at(socket))
            .await
            .map_err(|e| format!("the DisplaySwarm daemon is not running ({e})"))?;
        client.request(Request::Wifi { op: "start_qr_pairing".into(), args: serde_json::Value::Null }).await
    })?;
    let Response::Wifi { data } = reply else { return Err(format!("unexpected reply: {reply:?}")) };
    let payload = data["payload"].as_str().ok_or("the daemon sent no pairing code")?;
    let code = displayswarm_host::transport::pairing::qr_text(payload)?;
    let colour = std::io::IsTerminal::is_terminal(&std::io::stdout());
    for line in code.lines() {
        if colour {
            // Black on white whatever the theme: on a dark terminal the code would
            // come out inverted, which many scanners do not read.
            println!("\x1b[38;5;16;48;5;231m{line}\x1b[0m");
        } else {
            println!("{line}");
        }
    }
    println!("In the DisplaySwarm app, tap \"Scan pairing code\". Valid for {} seconds, for one phone.", data["valid_secs"]);
    Ok(())
}

fn main() {
    #[cfg(windows)]
    logging::attach_parent_console();
    let mut socket = default_socket_path();
    let mut tray = true;
    let mut start_server = None;
    let mut pair_qr = false;
    let mut args = std::env::args().skip(1);
    while let Some(a) = args.next() {
        if let Some(code) = displayswarm_host::transport::usb_driver::handle_flag(&a) {
            std::process::exit(code);
        }
        if let Some(code) = displayswarm_host::display::driver_setup::handle_flag(&a) {
            std::process::exit(code);
        }
        match a.as_str() {
            "--socket" => match args.next() {
                Some(p) => socket = p.into(),
                None => return eprintln!("--socket needs a path"),
            },
            "--no-tray" => tray = false,
            "--no-server" => start_server = Some(false),
            "--pair-qr" => pair_qr = true,
            "-h" | "--help" => {
                return println!("usage: displayswarm-hostd [--socket PATH] [--no-tray] [--no-server] [--pair-qr] [--install-usb-driver | --uninstall-usb-driver] [--install-display-driver | --uninstall-display-driver]");
            }
            other => return eprintln!("unknown argument {other:?} (try --help)"),
        }
    }

    if pair_qr {
        if let Err(e) = print_pairing_code(socket) {
            eprintln!("displayswarm-hostd: {e}");
            std::process::exit(1);
        }
        return;
    }

    let logs = logging::LogBuffer::new();
    logging::init(&logs);

    let runtime = match tokio::runtime::Builder::new_multi_thread().enable_all().build() {
        Ok(r) => r,
        Err(e) => return eprintln!("cannot start the async runtime: {e}"),
    };
    let code = runtime.block_on(async move {
        let transport = transport_at(socket);
        let daemon = match daemon::start(DaemonOptions { transport, tray, start_server, manager: None, logs }).await {
            Ok(d) => d,
            Err(e) => {
                log::error!("{e}");
                eprintln!("displayswarm-hostd: {e}");
                return 1;
            }
        };
        #[cfg(unix)]
        let mut term = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()).ok();
        // Windows has no SIGTERM; Ctrl-C (and the console close event) arrive as `ctrl_c`.
        #[cfg(not(unix))]
        let mut term: Option<tokio::signal::windows::CtrlClose> = tokio::signal::windows::ctrl_close().ok();
        tokio::select! {
            _ = daemon.wait_quit() => log::info!("Quit requested"),
            _ = tokio::signal::ctrl_c() => log::info!("Interrupted"),
            _ = async { match term.as_mut() { Some(t) => { t.recv().await; } None => std::future::pending().await } } => {
                log::info!("Terminated")
            }
        }
        daemon.shutdown().await;
        0
    });
    // Background blocking tasks (the encoder probe) must not delay the exit.
    runtime.shutdown_timeout(std::time::Duration::from_secs(2));
    std::process::exit(code);
}
