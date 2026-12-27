//! Hardware H.264 encoding through the system ffmpeg (libavcodec).
//!
//! One code path drives every vendor encoder (`h264_vaapi`, `h264_qsv`,
//! `h264_nvenc`, `h264_amf`, `h264_mf`); only the private options differ. That
//! keeps the vendor SDKs out of this crate: ffmpeg already knows how to talk to
//! VA-API, oneVPL, NVENC, AMF and Media Foundation, and it is the one library
//! that behaves the same on Linux and Windows.
//!
//! Colour conversion is done on the CPU with SIMD (`convert.rs`) and the NV12
//! result is uploaded; at 2400x1088 that costs ~1-2 ms, so a GPU conversion
//! filter graph would add moving parts for no measurable win.

use super::convert::{self, nv12_len};
use super::stream::{IdrScheduler, Packetizer, VBV_FRAMES};
use super::{check_frame, BoxError, EncodedPacket, VideoEncoder};
use crate::capture::Frame;
use ffmpeg_next::ffi::*;
use std::ffi::{CStr, CString};
use std::os::raw::c_int;
use std::ptr;

/// Backends in probe order (see `create_default_encoder`). `h264_mf` and `h264_amf`
/// simply fail to be found on platforms where ffmpeg was not built with them.
#[cfg(not(target_os = "windows"))]
pub const HW_BACKENDS: &[&str] = &["h264_vaapi", "h264_qsv", "h264_nvenc", "h264_amf", "h264_mf"];
/// Windows: no VA-API. NVENC first (discrete NVIDIA), then Intel QSV, AMD AMF,
/// and Media Foundation (any vendor's MFT) as the last hardware option before x264.
#[cfg(target_os = "windows")]
pub const HW_BACKENDS: &[&str] = &["h264_nvenc", "h264_qsv", "h264_amf", "h264_mf"];

/// Software x264 through libavcodec: the last fallback on Windows, where the
/// direct `x264` backend has no library to link (see `encoder::open_backend`).
/// Same settings as `x264.rs`: `superfast`/`zerolatency`, no scenecut IDRs,
/// SPS/PPS in front of every IDR.
pub const LIBX264: &str = "libx264";

const VAAPI_COMPRESSION_LEVEL: i32 = 4;

#[cfg(target_os = "windows")]
type HwFrames = super::zerocopy_win::D3d11Hw;
#[cfg(not(target_os = "windows"))]
type HwFrames = ();

pub(super) fn av_err(code: c_int) -> String {
    let mut buf = [0i8; 128];
    // Safety: buf is a valid writable buffer of the stated size.
    unsafe { av_strerror(code, buf.as_mut_ptr(), buf.len()) };
    let s = unsafe { CStr::from_ptr(buf.as_ptr()) }.to_string_lossy().into_owned();
    format!("{} ({})", s, code)
}

fn check(code: c_int, what: &str) -> Result<c_int, BoxError> {
    if code < 0 {
        Err(format!("{}: {}", what, av_err(code)).into())
    } else {
        Ok(code)
    }
}

/// Everything needed to (re)open a codec context; kept so a bitrate change can reinit.
#[derive(Clone)]
struct Config {
    codec: &'static str,
    width: u32,
    height: u32,
    fps: u32,
    bitrate_kbps: u32,
    /// VA-API render node, if the backend needs one.
    device: Option<String>,
    /// Try VDEnc low-power mode (VA-API and QSV); falls back to the full encoder if it is refused.
    low_power: bool,
    /// Constant quality at this QP instead of CBR (wired links).
    qp: Option<u32>,
}

/// Private options per encoder: low latency, CBR (or constant QP), High
/// profile, single frame in flight.
fn private_options(cfg: &Config) -> Vec<(&'static str, String)> {
    let mut o: Vec<(&'static str, String)> = match cfg.codec {
        "h264_vaapi" => {
            let rc = if cfg.qp.is_some() { "CQP" } else { "CBR" };
            let mut o = vec![("async_depth", "1"), ("rc_mode", rc), ("profile", "high")];
            if cfg.low_power {
                o.push(("low_power", "1"));
            }
            o
        }
        "h264_qsv" => {
            let mut o = vec![
                ("async_depth", "1"),
                ("preset", "veryfast"),
                ("look_ahead", "0"),
                // Hint for the driver's rate control; older runtimes reject it (ignored).
                ("scenario", "displayremoting"),
                ("forced_idr", "1"),
                ("profile", "high"),
            ];
            // VDEnc: the fixed-function encoder. The full encoder runs its motion
            // search on the shader cores the compositor draws with, which makes
            // the whole desktop stutter on an integrated GPU.
            if cfg.low_power {
                o.push(("low_power", "1"));
            }
            o
        }
        "h264_nvenc" => vec![
            ("preset", "p3"),
            ("tune", "ull"),
            ("rc", "cbr"),
            ("zerolatency", "1"),
            ("delay", "0"),
            ("forced-idr", "1"),
            ("profile", "high"),
        ],
        "h264_amf" => vec![
            ("usage", "ultralowlatency"),
            ("rc", "cbr"),
            ("profile", "high"),
            ("quality", "speed"),
            ("forced_idr", "1"),
        ],
        "h264_mf" => vec![
            ("rate_control", "cbr"),
            ("scenario", "display_remoting"),
            ("hw_encoding", "1"),
        ],
        LIBX264 => vec![
            ("preset", "superfast"),
            ("tune", "zerolatency"),
            ("profile", "high"),
            ("x264-params", "scenecut=0:repeat-headers=1:annexb=1:aud=0"),
        ],
        _ => vec![],
    }
    .into_iter()
    .map(|(k, v)| (k, v.to_string()))
    .collect();
    if let Some(qp) = cfg.qp {
        let qp = qp.to_string();
        match cfg.codec {
            "h264_vaapi" => o.push(("qp", qp)),
            "h264_nvenc" => {
                o.retain(|(k, _)| *k != "rc");
                o.push(("rc", "constqp".into()));
                o.push(("qp", qp));
            }
            "h264_amf" => {
                o.retain(|(k, _)| *k != "rc");
                o.push(("rc", "cqp".into()));
                o.push(("qp_i", qp.clone()));
                o.push(("qp_p", qp));
            }
            // CRF like x264.rs; the bitrate cap is set on the context in `Inner::open`.
            LIBX264 => o.push(("crf", qp)),
            // QSV takes global_quality with the qscale flag (see `Inner::open`);
            // Media Foundation keeps CBR.
            _ => {}
        }
    }
    o
}

/// An opened codec context plus the hardware/scratch objects tied to its lifetime.
struct Inner {
    ctx: *mut AVCodecContext,
    hw_device: *mut AVBufferRef,
    hw_frames: *mut AVBufferRef,
    sw_frame: *mut AVFrame,
    hw_frame: *mut AVFrame,
    pkt: *mut AVPacket,
}

impl Drop for Inner {
    fn drop(&mut self) {
        // Safety: each pointer is either null or owned by us; the ffmpeg free
        // functions take a pointer-to-pointer and null it.
        unsafe {
            av_packet_free(&mut self.pkt);
            av_frame_free(&mut self.sw_frame);
            av_frame_free(&mut self.hw_frame);
            avcodec_free_context(&mut self.ctx);
            av_buffer_unref(&mut self.hw_frames);
            av_buffer_unref(&mut self.hw_device);
        }
    }
}

/// Encoders that take a new bitrate on the open context. FFmpeg's QSV wrapper
/// notices the changed rate fields on the next frame and resets its session in
/// a few milliseconds, where a full reinit costs seconds (a new MFX session):
/// long enough for the phone to read the stall as congestion and ask for yet
/// another bitrate, so the stream never recovers. Some drivers refuse the
/// reset (UHD 620, low-power mode: EINVAL on the next frame, whichever rate
/// fields change), and the refusal costs a full reinit with the stream stopped.
/// So low-power sessions are not asked: they get a [`Replacement`].
fn has_live_bitrate(codec: &str, low_power: bool) -> bool {
    codec == "h264_qsv" && !low_power && !LIVE_BITRATE_REFUSED.load(std::sync::atomic::Ordering::Relaxed)
}

/// A Quick Sync device on the Intel GPU. Without one FFmpeg goes through every
/// GPU to find it, which on a laptop wakes the discrete one up.
#[cfg(target_os = "windows")]
fn intel_qsv_device() -> Result<*mut AVBufferRef, BoxError> {
    // Safety: plain libavutil calls; what was created is released on failure.
    unsafe {
        let mut opts: *mut AVDictionary = ptr::null_mut();
        av_dict_set(&mut opts, c"vendor_id".as_ptr(), c"0x8086".as_ptr(), 0);
        let mut d3d: *mut AVBufferRef = ptr::null_mut();
        let r = av_hwdevice_ctx_create(&mut d3d, AVHWDeviceType::AV_HWDEVICE_TYPE_D3D11VA, ptr::null(), opts, 0);
        av_dict_free(&mut opts);
        check(r, "open the Intel GPU")?;
        let mut qsv: *mut AVBufferRef = ptr::null_mut();
        let r = av_hwdevice_ctx_create_derived(&mut qsv, AVHWDeviceType::AV_HWDEVICE_TYPE_QSV, d3d, 0);
        av_buffer_unref(&mut d3d); // the derived device keeps its own reference
        check(r, "derive a Quick Sync device")?;
        Ok(qsv)
    }
}

/// Whether opening this encoder takes long enough (seconds) to be done beside
/// the running one. The others open quickly, and Media Foundation ties its
/// objects to the thread that opened them.
fn opens_in_background(codec: &str) -> bool {
    codec == "h264_qsv"
}

/// The rate-control buffer in bits: [`VBV_FRAMES`] frames. Quick Sync also takes
/// it as the size of the largest frame and cuts off what does not fit, which
/// leaves the lower part of a keyframe green (seen at 2500 kbps and 90 fps:
/// 7 kB). So there it always has room for a coarse whole picture.
fn vbv_bits(cfg: &Config, bitrate: i64) -> i32 {
    let frames = (bitrate * VBV_FRAMES as i64 / cfg.fps.max(1) as i64).max(1);
    let whole_picture = if cfg.codec == "h264_qsv" { cfg.width as i64 * cfg.height as i64 / 4 } else { 0 };
    frames.max(whole_picture).min(i32::MAX as i64) as i32
}

/// Keyframes come from [`IdrScheduler`], not from the encoder. Quick Sync keeps
/// this in 16 bits: 1 << 20 became 0, its default of 256 frames, and those
/// keyframes kept pushing back the ones a bitrate increase waits for.
fn gop_size(codec: &str) -> i32 {
    if codec == "h264_qsv" { u16::MAX as i32 } else { 1 << 20 }
}

/// An owned context on its way between threads.
struct SendInner(Inner);

// Safety: a libavcodec context may be used from any thread, one at a time, and
// the pointers in `Inner` are owned by it alone.
unsafe impl Send for SendInner {}

/// A context at another bitrate, opened on its own thread while the current one
/// keeps encoding.
struct Replacement {
    cfg: Config,
    started: std::time::Instant,
    opened: std::sync::mpsc::Receiver<Result<SendInner, String>>,
    ready: Option<SendInner>,
}

impl Replacement {
    /// `hw`: for a zero-copy context, the pools it reads from.
    fn start(cfg: Config, hw: Option<HwFrames>) -> std::io::Result<Self> {
        let (tx, opened) = std::sync::mpsc::channel();
        let open = cfg.clone();
        std::thread::Builder::new().name("displayswarm-encoder-open".into()).spawn(move || {
            // Nobody waiting any more: the unsent context is closed here.
            let _ = tx.send(Inner::open_with(&open, hw.as_ref()).map(SendInner).map_err(|e| e.to_string()));
        })?;
        Ok(Replacement { cfg, started: std::time::Instant::now(), opened, ready: None })
    }
}

/// Closing a Quick Sync session can be slow as well.
fn close_in_background(old: SendInner) {
    // On failure the closure, and the context in it, is dropped right here.
    let _ = std::thread::Builder::new().name("displayswarm-encoder-close".into()).spawn(move || {
        let old = old; // the whole wrapper, not just its (not Send) field
        drop(old);
    });
}

/// Whether switching from `current` to a context opened at `ready` kbps still
/// helps, now that `wanted` is the latest request: the same direction, and
/// never more than was asked for.
fn still_useful(current: u32, ready: u32, wanted: Option<u32>) -> bool {
    match wanted {
        Some(w) if w < current => ready < current,
        Some(w) => ready > current && ready <= w,
        None => false,
    }
}

/// The driver refused a live change once: later encoders (a rotation, the
/// next session) reinitialise straight away instead of paying for another try.
static LIVE_BITRATE_REFUSED: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

/// Low-power Quick Sync opened once in this process, so this GPU has it.
static QSV_LOW_POWER_WORKS: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

/// Opens again after a failed low-power open, on a GPU known to have it.
const LOW_POWER_RETRIES: u32 = 3;
const LOW_POWER_RETRY_GAP: std::time::Duration = std::time::Duration::from_millis(400);

/// Calls `open` until it succeeds, at most `retries` times more than once.
fn open_retrying<T>(
    retries: u32,
    gap: std::time::Duration,
    mut open: impl FnMut() -> Result<T, BoxError>,
) -> Result<T, BoxError> {
    let mut left = retries;
    loop {
        match open() {
            Err(e) if left > 0 => {
                log::info!("Low-power encoder not available right now ({e}); trying again");
                left -= 1;
                std::thread::sleep(gap);
            }
            r => return r,
        }
    }
}

impl Inner {
    fn open(cfg: &Config) -> Result<Self, BoxError> {
        Self::open_with(cfg, None)
    }

    /// [`Inner::open`], but a low-power Quick Sync open that worked before is
    /// retried: it can fail for a moment while the display layout changes, and
    /// the full encoder used instead makes the desktop stutter for as long as
    /// the session lasts.
    fn open_first(cfg: &Config) -> Result<Self, BoxError> {
        use std::sync::atomic::Ordering::Relaxed;
        if cfg.codec != "h264_qsv" || !cfg.low_power {
            return Self::open(cfg);
        }
        let retries = if QSV_LOW_POWER_WORKS.load(Relaxed) { LOW_POWER_RETRIES } else { 0 };
        let opened = open_retrying(retries, LOW_POWER_RETRY_GAP, || Self::open(cfg));
        match &opened {
            Ok(_) => QSV_LOW_POWER_WORKS.store(true, Relaxed),
            Err(e) => log::warn!("h264_qsv: no low-power encoder ({e}); the full one can make the desktop stutter"),
        }
        opened
    }

    /// The same rate fields as [`Inner::open_with`]'s bitrate branch, on the
    /// open context. Only for [`has_live_bitrate`] encoders.
    fn set_live_bitrate(&mut self, cfg: &Config, kbps: u32) {
        let bitrate = kbps as i64 * 1000;
        // Safety: `ctx` is the live, opened context we own.
        unsafe {
            let c = &mut *self.ctx;
            c.bit_rate = bitrate;
            c.rc_max_rate = bitrate;
            c.rc_min_rate = bitrate;
            c.rc_buffer_size = vbv_bits(cfg, bitrate);
        }
    }

    /// `hw`: take Direct3D 11 frames from the zero-copy importer (QSV on Windows).
    fn open_with(cfg: &Config, hw: Option<&HwFrames>) -> Result<Self, BoxError> {
        let name = CString::new(cfg.codec).unwrap();
        // Safety: plain libavcodec setup; every pointer is checked before use and
        // `Inner::drop` releases whatever was created if we bail out part-way.
        unsafe {
            let codec = avcodec_find_encoder_by_name(name.as_ptr());
            if codec.is_null() {
                return Err(format!("{} is not available in this ffmpeg build", cfg.codec).into());
            }
            let mut this = Inner {
                ctx: avcodec_alloc_context3(codec),
                hw_device: ptr::null_mut(),
                hw_frames: ptr::null_mut(),
                sw_frame: av_frame_alloc(),
                hw_frame: av_frame_alloc(),
                pkt: av_packet_alloc(),
            };
            if this.ctx.is_null() || this.sw_frame.is_null() || this.hw_frame.is_null() || this.pkt.is_null() {
                return Err("ffmpeg allocation failed".into());
            }
            let c = &mut *this.ctx;
            let fps = cfg.fps.max(1) as i32;
            let bitrate = cfg.bitrate_kbps as i64 * 1000;

            c.width = cfg.width as i32;
            c.height = cfg.height as i32;
            c.time_base = AVRational { num: 1, den: 1_000_000 }; // frame pts are microseconds
            c.framerate = AVRational { num: fps, den: 1 };
            // We schedule IDRs ourselves via pict_type; never let the encoder add its own.
            c.gop_size = gop_size(cfg.codec);
            c.max_b_frames = 0;
            match cfg.qp {
                // Constant quality: no bitrate target for the rate control to
                // starve frames against (CBR with a one-frame VBV gave a fresh
                // desktop keyframe ~20 dB PSNR, visibly blocky).
                Some(qp) if cfg.codec != "h264_mf" => {
                    if cfg.codec == "h264_qsv" {
                        c.flags |= AV_CODEC_FLAG_QSCALE as c_int;
                        c.global_quality = (qp as i32) * FF_QP2LAMBDA as i32;
                    }
                    if cfg.codec == LIBX264 {
                        // Capped CRF, as x264.rs: a burst of motion cannot outrun USB 2.
                        let cap = super::WIRED_MAX_KBPS as i64 * 1000;
                        c.rc_max_rate = cap;
                        c.rc_buffer_size = ((cap * VBV_FRAMES as i64) / fps as i64).max(1) as i32;
                    }
                }
                _ => {
                    c.bit_rate = bitrate;
                    c.rc_max_rate = bitrate;
                    c.rc_min_rate = bitrate; // CBR for encoders that key off min/max
                    c.rc_buffer_size = vbv_bits(cfg, bitrate);
                }
            }
            c.profile = 100; // High
            if cfg.codec == "h264_vaapi" {
                // Driver speed/quality trade-off (1 = best, 7 = fastest). Tunable for
                // experiments via DISPLAYSWARM_VAAPI_LEVEL.
                c.compression_level = std::env::var("DISPLAYSWARM_VAAPI_LEVEL")
                    .ok()
                    .and_then(|v| v.parse().ok())
                    .unwrap_or(VAAPI_COMPRESSION_LEVEL);
            }
            // Hardware encoders do not benefit from frame threads; x264 uses sliced
            // threads under `zerolatency`, one per physical core as in x264.rs.
            c.thread_count = if cfg.codec == LIBX264 { num_cpus::get_physical().max(1) as i32 } else { 1 };
            // VUI colour description; must match convert.rs.
            c.color_primaries = AVColorPrimaries::AVCOL_PRI_BT709;
            c.color_trc = AVColorTransferCharacteristic::AVCOL_TRC_BT709;
            c.colorspace = AVColorSpace::AVCOL_SPC_BT709;
            c.color_range = if convert::FULL_RANGE {
                AVColorRange::AVCOL_RANGE_JPEG
            } else {
                AVColorRange::AVCOL_RANGE_MPEG
            };

            if cfg.codec == "h264_vaapi" {
                let dev = cfg.device.as_ref().map(|d| CString::new(d.as_str()).unwrap());
                check(
                    av_hwdevice_ctx_create(
                        &mut this.hw_device,
                        AVHWDeviceType::AV_HWDEVICE_TYPE_VAAPI,
                        dev.as_ref().map_or(ptr::null(), |d| d.as_ptr()),
                        ptr::null_mut(),
                        0,
                    ),
                    "open VA-API device",
                )?;
                this.hw_frames = av_hwframe_ctx_alloc(this.hw_device);
                if this.hw_frames.is_null() {
                    return Err("av_hwframe_ctx_alloc failed".into());
                }
                let fc = &mut *((*this.hw_frames).data as *mut AVHWFramesContext);
                fc.format = AVPixelFormat::AV_PIX_FMT_VAAPI;
                fc.sw_format = AVPixelFormat::AV_PIX_FMT_NV12;
                fc.width = cfg.width as i32;
                fc.height = cfg.height as i32;
                fc.initial_pool_size = 8;
                check(av_hwframe_ctx_init(this.hw_frames), "init VA-API frame pool")?;
                c.hw_frames_ctx = av_buffer_ref(this.hw_frames);
                c.pix_fmt = AVPixelFormat::AV_PIX_FMT_VAAPI;
            } else {
                #[cfg(target_os = "windows")]
                if let Some(hw) = hw {
                    // Zero-copy QSV: Direct3D 11 NV12 textures derived to QSV surfaces.
                    c.hw_frames_ctx = hw.frames_ref();
                    c.hw_device_ctx = hw.device_ref();
                    c.pix_fmt = AVPixelFormat::AV_PIX_FMT_QSV;
                } else {
                    c.pix_fmt = AVPixelFormat::AV_PIX_FMT_NV12;
                    if cfg.codec == "h264_qsv" {
                        match intel_qsv_device() {
                            Ok(dev) => {
                                this.hw_device = dev;
                                c.hw_device_ctx = av_buffer_ref(dev);
                            }
                            // It then looks for the GPU itself, which is slower.
                            Err(e) => log::debug!("h264_qsv: no Direct3D device on the Intel GPU ({e})"),
                        }
                    }
                }
                #[cfg(not(target_os = "windows"))]
                {
                    let _ = hw;
                    c.pix_fmt = AVPixelFormat::AV_PIX_FMT_NV12;
                }
            }

            for (k, v) in private_options(cfg) {
                let (k, v) = (CString::new(k).unwrap(), CString::new(v).unwrap());
                let r = av_opt_set(c.priv_data, k.as_ptr(), v.as_ptr(), 0);
                if r < 0 {
                    log::debug!("{}: option {:?}={:?} rejected: {}", cfg.codec, k, v, av_err(r));
                }
            }

            check(avcodec_open2(this.ctx, codec, ptr::null_mut()), &format!("open {}", cfg.codec))?;

            let sf = &mut *this.sw_frame;
            sf.format = AVPixelFormat::AV_PIX_FMT_NV12 as c_int;
            sf.width = cfg.width as i32;
            sf.height = cfg.height as i32;
            Ok(this)
        }
    }

    /// Feeds one NV12 image and collects whatever the encoder returns. With
    /// `async_depth=1` and no B-frames this is exactly one packet per frame.
    fn encode(
        &mut self,
        cfg: &Config,
        nv12: &mut [u8],
        pts: i64,
        force_idr: bool,
    ) -> Result<Vec<(Vec<u8>, bool)>, BoxError> {
        let (w, h) = (cfg.width as usize, cfg.height as usize);
        // Safety: sw_frame points at `nv12`, which stays alive and unmodified until
        // send_frame returns; ffmpeg copies or transfers it before then.
        unsafe {
            let sf = &mut *self.sw_frame;
            sf.data[0] = nv12.as_mut_ptr();
            sf.data[1] = nv12.as_mut_ptr().add(w * h);
            sf.linesize[0] = w as i32;
            sf.linesize[1] = w as i32;
            sf.pts = pts;
            sf.pict_type = if force_idr {
                AVPictureType::AV_PICTURE_TYPE_I
            } else {
                AVPictureType::AV_PICTURE_TYPE_NONE
            };
            sf.color_range = (*self.ctx).color_range;
            sf.colorspace = (*self.ctx).colorspace;
            sf.color_primaries = (*self.ctx).color_primaries;
            sf.color_trc = (*self.ctx).color_trc;

            let send = if self.hw_frames.is_null() {
                avcodec_send_frame(self.ctx, self.sw_frame)
            } else {
                let hf = self.hw_frame;
                av_frame_unref(hf);
                check(av_hwframe_get_buffer(self.hw_frames, hf, 0), "get VA-API surface")?;
                check(av_hwframe_transfer_data(hf, self.sw_frame, 0), "upload NV12 to VA-API surface")?;
                (*hf).pts = pts;
                (*hf).pict_type = sf.pict_type;
                (*hf).color_range = sf.color_range;
                (*hf).colorspace = sf.colorspace;
                (*hf).color_primaries = sf.color_primaries;
                (*hf).color_trc = sf.color_trc;
                avcodec_send_frame(self.ctx, hf)
            };
            check(send, "send frame")?;
            self.receive_packets()
        }
    }

    /// Encodes a picture already in a hardware surface (zero-copy capture).
    #[cfg(any(target_os = "linux", target_os = "windows"))]
    fn encode_surface(&mut self, surface: *mut AVFrame, pts: i64, force_idr: bool) -> Result<Vec<(Vec<u8>, bool)>, BoxError> {
        // Safety: `surface` is a live VA-API frame on this encoder's VADisplay.
        unsafe {
            let f = &mut *surface;
            f.pts = pts;
            f.pict_type = if force_idr { AVPictureType::AV_PICTURE_TYPE_I } else { AVPictureType::AV_PICTURE_TYPE_NONE };
            f.color_range = (*self.ctx).color_range;
            f.colorspace = (*self.ctx).colorspace;
            f.color_primaries = (*self.ctx).color_primaries;
            f.color_trc = (*self.ctx).color_trc;
            check(avcodec_send_frame(self.ctx, surface), "send frame")?;
            self.receive_packets()
        }
    }

    /// Whatever the encoder has ready. With `async_depth=1` and no B-frames
    /// this is exactly one packet per frame.
    fn receive_packets(&mut self) -> Result<Vec<(Vec<u8>, bool)>, BoxError> {
        // Safety: ctx and pkt are live; packet data is copied before unref.
        unsafe {
            let mut out = Vec::with_capacity(1);
            loop {
                let r = avcodec_receive_packet(self.ctx, self.pkt);
                if r == AVERROR(EAGAIN) || r == AVERROR_EOF {
                    break;
                }
                check(r, "receive packet")?;
                let p = &*self.pkt;
                let data = std::slice::from_raw_parts(p.data, p.size as usize).to_vec();
                out.push((data, p.flags & AV_PKT_FLAG_KEY as c_int != 0));
                av_packet_unref(self.pkt);
            }
            Ok(out)
        }
    }

    /// SPS/PPS from the codec extradata, if the backend provides any.
    fn extradata(&self) -> Vec<u8> {
        // Safety: extradata is valid for extradata_size bytes while the context lives.
        unsafe {
            let c = &*self.ctx;
            if c.extradata.is_null() || c.extradata_size <= 0 {
                Vec::new()
            } else {
                std::slice::from_raw_parts(c.extradata, c.extradata_size as usize).to_vec()
            }
        }
    }
}

pub struct FfmpegEncoder {
    cfg: Config,
    inner: Inner,
    nv12: Vec<u8>,
    packetizer: Packetizer,
    idr: IdrScheduler,
    last_pts: i64,
    /// Bitrate to apply at the next IDR (ffmpeg cannot change it on an open context).
    pending_bitrate: Option<u32>,
    /// Bitrate changes go to the open context ([`has_live_bitrate`]) until one
    /// is refused; then they reinitialise, as for other encoders.
    live_bitrate: bool,
    /// A live change was just made: a failing next frame means it was refused.
    live_check: bool,
    /// No bitrate reinit before this: a slow reinit (seconds, for QSV) stalls
    /// the stream, the phone reads the stall as congestion and asks for
    /// another bitrate, and back-to-back reinits never let it recover.
    reinit_after: Option<std::time::Instant>,
    /// The next context of an encoder that is slow to open (Quick Sync).
    replacement: Option<Replacement>,
    /// Zero-copy importer for DMA-BUF frames, built on the first one.
    #[cfg(target_os = "linux")]
    zc: Option<super::zerocopy::VaapiImport>,
    /// Bumped whenever `inner` is reopened: the importer must follow its device.
    inner_gen: u64,
    #[cfg(target_os = "linux")]
    zc_gen: u64,
    /// Zero-copy QSV encoder (Direct3D 11 frames), built on the first GPU frame.
    #[cfg(target_os = "windows")]
    wzc: Option<WinZc>,
    /// Bumped with `inner_gen`; `wzc` follows the config it was opened with.
    #[cfg(target_os = "windows")]
    wzc_gen: u64,
    /// GPU frames are wanted.
    #[cfg(target_os = "windows")]
    gpu_frames: bool,
    /// The bitrate changed while zero-copy was on: `inner` still has the old one.
    #[cfg(target_os = "windows")]
    cpu_context_stale: bool,
    /// For the CPU copy of a GPU frame when zero-copy fails mid-stream.
    #[cfg(target_os = "windows")]
    scaler: crate::capture::scale::Scaler,
}

/// The zero-copy pipeline on Windows: a second QSV context that takes
/// Direct3D 11 frames, and the video processor feeding it.
#[cfg(target_os = "windows")]
struct WinZc {
    // Field order matters: the codec goes before the pools it reads.
    inner: Inner,
    import: super::zerocopy_win::D3d11Import,
}

// Safety: the codec context and buffers are owned exclusively by this struct and
// only ever used from one thread at a time.
unsafe impl Send for FfmpegEncoder {}

fn candidate_devices(codec: &str) -> Vec<Option<String>> {
    if codec != "h264_vaapi" {
        return vec![None];
    }
    let mut v = Vec::new();
    if let Ok(d) = std::env::var("DISPLAYSWARM_VAAPI_DEVICE") {
        v.push(Some(d));
    }
    if let Ok(rd) = std::fs::read_dir("/dev/dri") {
        let mut nodes: Vec<String> = rd
            .filter_map(|e| e.ok())
            .map(|e| e.path().to_string_lossy().into_owned())
            .filter(|p| p.contains("renderD"))
            .collect();
        nodes.sort();
        v.extend(nodes.into_iter().map(Some));
    }
    v.push(None); // let ffmpeg choose
    v
}

impl FfmpegEncoder {
    /// Opens `codec` (e.g. "h264_vaapi"). Fails if the encoder is missing or the
    /// hardware refuses to initialise; the caller then tries the next backend.
    pub fn try_new(
        codec: &'static str,
        width: u32,
        height: u32,
        fps: u32,
        bitrate_kbps: u32,
        qp: Option<u32>,
    ) -> Result<Self, BoxError> {
        if width == 0 || height == 0 || width % 2 != 0 || height % 2 != 0 {
            return Err(format!("invalid dimensions {}x{}", width, height).into());
        }
        // Quiet ffmpeg while probing: a missing GPU is normal, not an error worth printing.
        unsafe { av_log_set_level(AV_LOG_FATAL as c_int) };
        let mut last_err: BoxError = "no device".into();
        for device in candidate_devices(codec) {
            for low_power in [true, false] {
                if low_power && codec != "h264_vaapi" && codec != "h264_qsv" {
                    continue;
                }
                let cfg = Config { codec, width, height, fps, bitrate_kbps, device: device.clone(), low_power, qp };
                match Inner::open_first(&cfg) {
                    Ok(inner) => {
                        unsafe { av_log_set_level(AV_LOG_ERROR as c_int) };
                        let rate = match qp {
                            Some(q) if codec != "h264_mf" => format!("constant quality QP {q}"),
                            _ => format!("{bitrate_kbps} kbps CBR"),
                        };
                        log::info!(
                            "{} ready: {}x{} @ {} fps, {}, device {:?}, low_power {}",
                            codec, width, height, fps, rate, device, low_power
                        );
                        // h264_mf ignores the context's colour fields; the
                        // packetizer writes them into its SPS (others pass as is).
                        let mut packetizer = Packetizer::with_signal(convert::VIDEO_SIGNAL);
                        packetizer.set_config(&inner.extradata());
                        #[cfg(target_os = "linux")]
                        if codec == "h264_vaapi" {
                            let wanted = std::env::var("DISPLAYSWARM_ZEROCOPY").map(|v| v != "0").unwrap_or(true);
                            let ok = wanted && super::zerocopy::VaapiImport::supported(inner.hw_device, &render_node(&device));
                            crate::capture::set_gpu_frames(ok);
                            log::info!("{codec}: zero-copy capture {}", if ok { "on" } else if wanted { "unavailable (no DRM device)" } else { "off (DISPLAYSWARM_ZEROCOPY=0)" });
                        }
                        #[cfg(target_os = "windows")]
                        if codec == "h264_qsv" {
                            crate::capture::set_encoder_vendor(0x8086);
                            let wanted = std::env::var("DISPLAYSWARM_ZEROCOPY").map(|v| v == "1").unwrap_or(false);
                            crate::capture::set_gpu_frames(wanted);
                            log::debug!("{codec}: zero-copy for screen capture {}", if wanted { "on (checked on the first frame)" } else { "off (set DISPLAYSWARM_ZEROCOPY=1 to try it)" });
                        }
                        return Ok(Self {
                            cfg,
                            inner,
                            nv12: vec![0u8; nv12_len(width as usize, height as usize)],
                            packetizer,
                            idr: IdrScheduler::new(),
                            last_pts: -1,
                            pending_bitrate: None,
                            live_bitrate: has_live_bitrate(codec, low_power),
                            live_check: false,
                            reinit_after: None,
                            replacement: None,
                            #[cfg(target_os = "linux")]
                            zc: None,
                            inner_gen: 0,
                            #[cfg(target_os = "linux")]
                            zc_gen: 0,
                            #[cfg(target_os = "windows")]
                            wzc: None,
                            #[cfg(target_os = "windows")]
                            wzc_gen: 0,
                            #[cfg(target_os = "windows")]
                            gpu_frames: codec == "h264_qsv" && std::env::var("DISPLAYSWARM_ZEROCOPY").map_or(true, |v| v != "0"),
                            #[cfg(target_os = "windows")]
                            cpu_context_stale: false,
                            #[cfg(target_os = "windows")]
                            scaler: crate::capture::scale::Scaler::new(),
                        });
                    }
                    Err(e) => {
                        log::debug!("{} init failed (device {:?}, low_power {}): {}", codec, device, low_power, e);
                        last_err = e;
                    }
                }
            }
        }
        unsafe { av_log_set_level(AV_LOG_ERROR as c_int) };
        Err(last_err)
    }
}

/// The render node the VA-API device was opened on (ffmpeg's default when none was named).
#[cfg(target_os = "linux")]
fn render_node(device: &Option<String>) -> String {
    device.clone().unwrap_or_else(|| "/dev/dri/renderD128".into())
}

impl FfmpegEncoder {
    /// Applies bitrate changes and says whether this frame has to be an IDR.
    fn prepare_frame(&mut self, timestamp_us: u64) -> bool {
        if opens_in_background(self.cfg.codec) && !self.live_bitrate {
            self.advance_replacement(timestamp_us);
            return self.idr.is_due(timestamp_us);
        }
        let want_idr = self.idr.is_due(timestamp_us);
        self.apply_pending_bitrate(want_idr);
        want_idr
    }

    /// Opens a context for the latest bitrate request beside the current one and
    /// switches to it on an IDR. Never waits for the driver.
    fn advance_replacement(&mut self, timestamp_us: u64) {
        use std::sync::mpsc::TryRecvError;
        let Some(mut r) = self.replacement.take() else {
            let waiting = self.reinit_after.is_some_and(|t| std::time::Instant::now() < t);
            if let Some(kbps) = self.pending_bitrate.filter(|_| !waiting) {
                match Replacement::start(Config { bitrate_kbps: kbps, ..self.cfg.clone() }, self.zero_copy_pools()) {
                    Ok(r) => self.replacement = Some(r),
                    Err(e) => self.replacement_failed(kbps, &e.to_string()),
                }
            }
            return;
        };
        if r.ready.is_none() {
            match r.opened.try_recv() {
                Ok(Ok(inner)) => r.ready = Some(inner),
                Ok(Err(e)) => return self.replacement_failed(r.cfg.bitrate_kbps, &e),
                Err(TryRecvError::Disconnected) => return self.replacement_failed(r.cfg.bitrate_kbps, "the opening thread died"),
                Err(TryRecvError::Empty) => {
                    self.replacement = Some(r);
                    return;
                }
            }
        }
        let (current, kbps) = (self.cfg.bitrate_kbps, r.cfg.bitrate_kbps);
        if !still_useful(current, kbps, self.pending_bitrate) {
            r.ready.take().map(close_in_background);
            return;
        }
        // A decrease is relief for a congested link and gets its own IDR; an
        // increase rides the next one the stream has anyway.
        if kbps < current {
            self.idr.request();
        }
        if !self.idr.is_due(timestamp_us) {
            self.replacement = Some(r);
            return;
        }
        let Some(SendInner(inner)) = r.ready.take() else { return };
        log::info!(
            "{}: bitrate {current} -> {kbps} kbps (new encoder, opened in the background, in use after {} ms)",
            r.cfg.codec,
            r.started.elapsed().as_millis()
        );
        self.packetizer.set_config(&inner.extradata());
        let old = self.swap_context(inner);
        close_in_background(SendInner(old));
        self.cfg = r.cfg;
        if self.pending_bitrate == Some(kbps) {
            self.pending_bitrate = None;
        }
    }

    #[cfg(target_os = "windows")]
    fn zero_copy_pools(&self) -> Option<HwFrames> {
        self.wzc.as_ref().map(|z| z.import.hw().share())
    }

    #[cfg(not(target_os = "windows"))]
    fn zero_copy_pools(&self) -> Option<HwFrames> {
        None
    }

    /// Puts `inner` in place of the context in use and returns that one.
    fn swap_context(&mut self, inner: Inner) -> Inner {
        #[cfg(target_os = "windows")]
        if let Some(z) = self.wzc.as_mut() {
            self.cpu_context_stale = true;
            return std::mem::replace(&mut z.inner, inner);
        }
        self.inner_gen += 1;
        std::mem::replace(&mut self.inner, inner)
    }

    /// Forgets a context still being opened: it belongs to pools that are gone.
    #[cfg(target_os = "windows")]
    fn drop_replacement(&mut self) {
        if let Some(ready) = self.replacement.take().and_then(|r| r.ready) {
            close_in_background(ready);
        }
    }

    fn replacement_failed(&mut self, kbps: u32, why: &str) {
        log::warn!("{}: could not open an encoder at {kbps} kbps, keeping the current one: {why}", self.cfg.codec);
        self.reinit_after = Some(std::time::Instant::now() + std::time::Duration::from_secs(5));
    }

    /// A bitrate change reinitialises the context; do it only on a frame that is
    /// an IDR anyway so the stream never sees a surprise keyframe.
    fn apply_pending_bitrate(&mut self, want_idr: bool) {
        if !want_idr {
            return;
        }
        if !self.live_bitrate && self.reinit_after.is_some_and(|t| std::time::Instant::now() < t) {
            return; // keep it pending; the latest request wins when the wait is over
        }
        if let Some(kbps) = self.pending_bitrate.take() {
            let mut cfg = self.cfg.clone();
            cfg.bitrate_kbps = kbps;
            if self.live_bitrate {
                // No new context: `inner_gen` stays, so the zero-copy importer is kept too.
                self.inner.set_live_bitrate(&cfg, kbps);
                #[cfg(target_os = "windows")]
                if let Some(z) = self.wzc.as_mut() {
                    z.inner.set_live_bitrate(&cfg, kbps);
                }
                log::info!("{}: bitrate {} -> {} kbps (live)", cfg.codec, self.cfg.bitrate_kbps, kbps);
                self.cfg = cfg;
                self.live_check = true;
                return;
            }
            let started = std::time::Instant::now();
            let opened = Inner::open(&cfg);
            self.note_reinit(started.elapsed());
            match opened {
                Ok(inner) => {
                    log::info!(
                        "{}: bitrate {} -> {} kbps (reinitialised at IDR in {} ms)",
                        cfg.codec,
                        self.cfg.bitrate_kbps,
                        kbps,
                        started.elapsed().as_millis()
                    );
                    self.inner = inner;
                    self.cfg = cfg;
                    self.inner_gen += 1;
                }
                Err(e) => log::warn!("{}: bitrate reinit failed, keeping old context: {}", cfg.codec, e),
            }
        }
    }

    /// After a reinit that took `took`, the next one waits ten times as long
    /// (capped at 30 s), so reinits cost at most about a tenth of the time.
    fn note_reinit(&mut self, took: std::time::Duration) {
        self.reinit_after = (took > std::time::Duration::from_millis(200))
            .then(|| std::time::Instant::now() + (took * 10).min(std::time::Duration::from_secs(30)));
    }

    fn packets(&mut self, out: Vec<(Vec<u8>, bool)>, timestamp_us: u64) -> Vec<EncodedPacket> {
        let mut packets = Vec::with_capacity(2);
        for (data, is_key) in out {
            if is_key {
                self.idr.mark_idr(timestamp_us);
            }
            packets.extend(self.packetizer.packetize(data, is_key, timestamp_us));
        }
        packets
    }

    /// Zero-copy: the frame is a DMA-BUF; the GPU scales, converts and encodes
    /// it. Any failure turns GPU frames off for good, and the capture goes back
    /// to CPU frames by itself (this frame is skipped).
    #[cfg(target_os = "linux")]
    fn encode_gpu(&mut self, frame: &Frame, g: &crate::capture::GpuFrame) -> Result<Vec<EncodedPacket>, BoxError> {
        if self.cfg.codec != "h264_vaapi" || self.inner.hw_device.is_null() {
            crate::capture::set_gpu_frames(false);
            return Ok(Vec::new());
        }
        let want_idr = self.prepare_frame(frame.timestamp_us);
        if self.zc.as_ref().is_some_and(|z| !z.matches(g) || self.zc_gen != self.inner_gen) {
            self.zc = None;
        }
        if self.zc.is_none() {
            // Safety: `inner.hw_device` is the live device of the codec open now.
            match unsafe { super::zerocopy::VaapiImport::new(self.inner.hw_device, &render_node(&self.cfg.device), g, self.cfg.width, self.cfg.height) } {
                Ok(z) => {
                    self.zc = Some(z);
                    self.zc_gen = self.inner_gen;
                }
                Err(e) => {
                    log::warn!("{}: zero-copy capture unavailable ({e}); using CPU frames", self.cfg.codec);
                    crate::capture::set_gpu_frames(false);
                    return Ok(Vec::new());
                }
            }
        }
        let surface = match self.zc.as_mut().unwrap().process(g) {
            Ok(s) => s,
            Err(e) => {
                log::warn!("{}: zero-copy frame failed ({e}); using CPU frames", self.cfg.codec);
                self.zc = None;
                crate::capture::set_gpu_frames(false);
                return Ok(Vec::new());
            }
        };
        let pts = (frame.timestamp_us as i64).max(self.last_pts + 1);
        self.last_pts = pts;
        let out = self.inner.encode_surface(surface, pts, want_idr)?;
        Ok(self.packets(out, frame.timestamp_us))
    }
}

#[cfg(target_os = "windows")]
impl FfmpegEncoder {
    /// Zero-copy: the frame is a Direct3D 11 texture; the GPU scales, converts
    /// and encodes it. Any failure turns GPU frames off for good and this frame
    /// is encoded from a CPU copy, so nothing is lost on a still screen.
    fn encode_gpu(&mut self, frame: &Frame, g: &crate::capture::GpuFrame) -> Result<Vec<EncodedPacket>, BoxError> {
        use super::zerocopy_win::D3d11Import;
        if self.cfg.codec != "h264_qsv" {
            self.gpu_frames = false;
            crate::capture::set_gpu_frames(false);
            return self.encode_gpu_on_cpu(frame, g);
        }
        let mut want_idr = self.prepare_frame(frame.timestamp_us);
        if self.wzc.as_ref().is_some_and(|z| !z.import.matches(g) || self.wzc_gen != self.inner_gen) {
            self.wzc = None;
        }
        if self.wzc.is_none() {
            self.drop_replacement();
            let built = D3d11Import::new(g, self.cfg.width, self.cfg.height).and_then(|import| {
                let inner = Inner::open_with(&self.cfg, Some(import.hw()))?;
                Ok(WinZc { inner, import })
            });
            match built {
                Ok(z) => {
                    log::info!("{}: zero-copy capture on ({}x{} texture -> {}x{} NV12)", self.cfg.codec, g.width, g.height, self.cfg.width, self.cfg.height);
                    self.packetizer.set_config(&z.inner.extradata());
                    self.wzc = Some(z);
                    self.wzc_gen = self.inner_gen;
                    want_idr = true; // a new context starts with an IDR
                }
                Err(e) => {
                    log::warn!("{}: zero-copy capture unavailable ({e}); using CPU frames", self.cfg.codec);
                    self.gpu_frames = false;
                    crate::capture::set_gpu_frames(false);
                    return self.encode_gpu_on_cpu(frame, g);
                }
            }
        }
        let pts = (frame.timestamp_us as i64).max(self.last_pts + 1);
        let z = self.wzc.as_mut().expect("just built");
        // Only the conversion reads the captured picture.
        let converted = match g.lock() {
            Ok(_lock) => z.import.process(g),
            Err(e) => {
                // The driver took the monitor away; a new capture follows.
                log::debug!("{}: frame skipped: {e}", self.cfg.codec);
                if want_idr {
                    self.idr.request();
                }
                return Ok(Vec::new());
            }
        };
        let out = converted.and_then(|surface| z.inner.encode_surface(surface, pts, want_idr));
        match out {
            Ok(out) => {
                self.last_pts = pts;
                Ok(self.packets(out, frame.timestamp_us))
            }
            Err(e) => {
                log::warn!("{}: zero-copy frame failed ({e}); using CPU frames", self.cfg.codec);
                self.drop_replacement();
                self.wzc = None;
                self.gpu_frames = false;
                crate::capture::set_gpu_frames(false);
                self.idr.request();
                self.encode_gpu_on_cpu(frame, g)
            }
        }
    }

    /// Reads the texture back, fits it to the encoder's size and encodes it
    /// on the CPU path (the capture then keeps sending CPU frames).
    fn encode_gpu_on_cpu(&mut self, frame: &Frame, g: &crate::capture::GpuFrame) -> Result<Vec<EncodedPacket>, BoxError> {
        let raw = g.read_bgra()?;
        let (w, h) = (self.cfg.width, self.cfg.height);
        let mut data = vec![0u8; w as usize * h as usize * 4];
        self.scaler.scale(&raw.data, raw.width, raw.height, raw.width as usize * 4, &mut data, w, h);
        self.idr.request();
        let cpu = Frame { width: w, height: h, format: crate::capture::PixelFormat::Bgra, data, timestamp_us: frame.timestamp_us, gpu: None };
        self.encode(&cpu)
    }
}

impl VideoEncoder for FfmpegEncoder {
    fn encode(&mut self, frame: &Frame) -> Result<Vec<EncodedPacket>, BoxError> {
        #[cfg(target_os = "windows")]
        if let Some(g) = frame.gpu.clone() {
            return self.encode_gpu(frame, &g);
        }
        #[cfg(target_os = "linux")]
        if let Some(g) = frame.gpu.clone() {
            return self.encode_gpu(frame, &g);
        }
        check_frame(frame, self.cfg.width, self.cfg.height)?;
        #[cfg(target_os = "windows")]
        if std::mem::take(&mut self.cpu_context_stale) {
            self.drop_replacement();
            self.wzc = None;
            self.inner = Inner::open(&self.cfg)?;
            self.inner_gen += 1;
            self.packetizer.set_config(&self.inner.extradata());
        }
        let want_idr = self.prepare_frame(frame.timestamp_us);

        convert::to_nv12(
            frame.format,
            &frame.data,
            self.cfg.width as usize,
            self.cfg.height as usize,
            &mut self.nv12,
        )?;

        // pts must be strictly increasing for the encoder's rate control.
        let pts = (frame.timestamp_us as i64).max(self.last_pts + 1);
        self.last_pts = pts;

        let cfg = self.cfg.clone();
        let out = match self.inner.encode(&cfg, &mut self.nv12, pts, want_idr) {
            Err(e) if std::mem::take(&mut self.live_check) => {
                // The driver refused the live change: reinitialise at the new
                // bitrate (on this frame, as an IDR) and do so from now on,
                // instead of failing over to a slower encoder.
                log::warn!("{}: live bitrate change refused ({e}); reinitialising instead from now on", cfg.codec);
                self.live_bitrate = false;
                LIVE_BITRATE_REFUSED.store(true, std::sync::atomic::Ordering::Relaxed);
                let started = std::time::Instant::now();
                self.inner = Inner::open(&cfg)?;
                self.note_reinit(started.elapsed());
                self.inner_gen += 1;
                self.inner.encode(&cfg, &mut self.nv12, pts, true)?
            }
            r => r?,
        };
        self.live_check = false;
        Ok(self.packets(out, frame.timestamp_us))
    }

    fn request_keyframe(&mut self) {
        self.idr.request();
    }

    fn set_bitrate(&mut self, kbps: u32) {
        if self.cfg.qp.is_some() && self.cfg.codec != "h264_mf" {
            // Constant quality has no bitrate to change.
            log::debug!("{}: ignoring a {kbps} kbps request in constant-quality mode", self.cfg.codec);
            return;
        }
        if kbps == 0 || kbps == self.cfg.bitrate_kbps {
            self.pending_bitrate = None;
            return;
        }
        // The reinit needs an IDR. A decrease is relief for a congested link and
        // cannot wait; an increase rides the next IDR the stream has anyway, so
        // it never adds a keyframe burst of its own.
        // (A context opened in the background asks for its IDR once it is ready.)
        let background = opens_in_background(self.cfg.codec) && !self.live_bitrate;
        if kbps < self.cfg.bitrate_kbps && !background {
            self.idr.request();
        }
        self.pending_bitrate = Some(kbps);
    }

    #[cfg(target_os = "windows")]
    fn takes_gpu_frames(&self) -> bool {
        self.gpu_frames
    }

    fn backend_name(&self) -> String {
        self.cfg.codec.to_string()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    #[test]
    fn a_passing_open_failure_is_retried() {
        let mut calls = 0;
        let r = open_retrying(3, Duration::ZERO, || {
            calls += 1;
            if calls < 3 { Err("busy".into()) } else { Ok(calls) }
        });
        assert_eq!(r.unwrap(), 3);
    }

    #[test]
    fn a_lasting_open_failure_is_returned_after_the_retries() {
        for retries in [0, 3] {
            let mut calls = 0;
            let r = open_retrying(retries, Duration::ZERO, || -> Result<(), BoxError> {
                calls += 1;
                Err("unsupported".into())
            });
            assert!(r.is_err());
            assert_eq!(calls, retries + 1);
        }
    }

    #[test]
    fn quick_sync_always_has_room_for_a_whole_keyframe() {
        let cfg = |codec| Config { codec, width: 1600, height: 720, fps: 90, bitrate_kbps: 0, device: None, low_power: true, qp: None };
        assert_eq!(vbv_bits(&cfg("h264_qsv"), 2_500_000), 288_000);
        assert_eq!(vbv_bits(&cfg("h264_qsv"), 20_000_000), 20_000_000 * VBV_FRAMES as i32 / 90);
        assert_eq!(vbv_bits(&cfg("h264_vaapi"), 2_500_000), 2_500_000 * VBV_FRAMES as i32 / 90);
        assert!((1..=u16::MAX as i32).contains(&gop_size("h264_qsv")));
    }

    #[test]
    fn a_replacement_is_used_only_while_it_still_helps() {
        assert!(still_useful(20, 14, Some(14)));
        assert!(still_useful(20, 14, Some(10)), "on the way down");
        assert!(still_useful(20, 10, Some(14)), "low enough");
        assert!(still_useful(10, 14, Some(20)), "on the way up");
        assert!(!still_useful(10, 20, Some(14)), "more than asked for");
        assert!(!still_useful(10, 20, Some(5)), "the link got worse");
        assert!(!still_useful(20, 14, Some(25)), "the link recovered");
        assert!(!still_useful(20, 14, None), "back to the current rate");
    }

    /// Frames must keep coming while the bitrate changes. Needs Quick Sync.
    #[test]
    #[ignore]
    fn bench_bitrate_change_does_not_stop_the_stream() {
        use std::time::Instant;
        let (w, h) = (1600u32, 720u32);
        let mut enc = FfmpegEncoder::try_new("h264_qsv", w, h, 60, 20_000, None).expect("h264_qsv");
        let mut data = vec![0u8; (w * h * 4) as usize];
        let start = Instant::now();
        let (mut worst, mut keys, mut n) = (Duration::ZERO, 0, 0u32);
        for (i, kbps) in [14_000u32, 9_000, 16_000].into_iter().enumerate() {
            enc.set_bitrate(kbps);
            let asked = Instant::now();
            while enc.cfg.bitrate_kbps != kbps {
                assert!(asked.elapsed() < Duration::from_secs(20), "the change to {kbps} never came");
                if i == 2 && enc.replacement.as_ref().is_some_and(|r| r.started.elapsed() > Duration::from_secs(8)) {
                    enc.request_keyframe(); // an increase waits for one
                }
                n += 1;
                data.iter_mut().step_by(97).for_each(|b| *b = b.wrapping_add(n as u8));
                let frame = Frame { width: w, height: h, format: crate::capture::PixelFormat::Bgra, data: data.clone(), timestamp_us: start.elapsed().as_micros() as u64, gpu: None };
                let t = Instant::now();
                keys += enc.encode(&frame).expect("encode").iter().filter(|p| p.frame_type == crate::protocol::FRAME_TYPE_KEY).count();
                worst = worst.max(t.elapsed());
                std::thread::sleep(Duration::from_millis(16).saturating_sub(t.elapsed()));
            }
            println!("-> {kbps} kbps after {} ms; {n} frames so far, slowest {} ms, {keys} key packets", asked.elapsed().as_millis(), worst.as_millis());
        }
        assert!(worst < Duration::from_millis(250), "a frame took {worst:?}");
    }

    /// How long the hardware encoders take to open and to close.
    #[test]
    #[ignore]
    fn bench_encoder_open_times() {
        for round in 0..6 {
            // The first rounds without NVIDIA's libraries in the process.
            for codec in ["h264_nvenc", "h264_qsv"].into_iter().skip((round < 3) as usize) {
                let cfg = Config { codec, width: 2000, height: 1200, fps: 90, bitrate_kbps: 20_000, device: None, low_power: true, qp: None };
                let t = std::time::Instant::now();
                let opened = Inner::open(&cfg);
                let open_ms = t.elapsed().as_millis();
                let ok = opened.is_ok();
                let t = std::time::Instant::now();
                drop(opened);
                println!("round {round} {codec}: open {open_ms} ms (ok: {ok}), close {} ms", t.elapsed().as_millis());
            }
        }
    }

    /// Writes the stream across bitrate changes to `DISPLAYSWARM_DUMP_OUT`, fed with
    /// the NV12 picture in `DISPLAYSWARM_DUMP_IN` (1600x720), to be looked at.
    #[test]
    #[ignore]
    fn dump_stream_across_bitrate_changes() {
        let (w, h) = (1600usize, 720usize);
        let picture = std::fs::read(std::env::var("DISPLAYSWARM_DUMP_IN").unwrap()).unwrap();
        assert_eq!(picture.len(), w * h * 3 / 2);
        let mut enc = FfmpegEncoder::try_new("h264_qsv", w as u32, h as u32, 90, 20_000, None).expect("h264_qsv");
        let start = std::time::Instant::now();
        let mut out = Vec::new();
        let mut n = 0usize;
        for kbps in [20_000u32, 2_500, 12_500] {
            if kbps != enc.cfg.bitrate_kbps {
                enc.set_bitrate(kbps);
            }
            let mut after = 0;
            while after < 60 {
                assert!(start.elapsed() < Duration::from_secs(50));
                n += 1;
                // Rolls sideways, so every frame has something new everywhere.
                let mut data = picture.clone();
                for row in data.chunks_exact_mut(w) {
                    row.rotate_left(n * 4 % w);
                }
                if enc.cfg.bitrate_kbps == kbps {
                    after += 1;
                }
                let frame = Frame { width: w as u32, height: h as u32, format: crate::capture::PixelFormat::Nv12, data, timestamp_us: start.elapsed().as_micros() as u64, gpu: None };
                for p in enc.encode(&frame).unwrap() {
                    if p.frame_type != crate::protocol::FRAME_TYPE_DELTA {
                        println!("frame {n} at {} kbps: type {}, {} bytes, starts {:02x?}", enc.cfg.bitrate_kbps, p.frame_type, p.data.len(), &p.data[..p.data.len().min(48)]);
                    }
                    out.extend_from_slice(&p.data);
                }
                std::thread::sleep(Duration::from_millis(16));
            }
            println!("{kbps} kbps until frame {n}");
        }
        std::fs::write(std::env::var("DISPLAYSWARM_DUMP_OUT").unwrap(), out).unwrap();
    }

    /// The same on the zero-copy path, with frames from the display driver.
    /// Adds a monitor. `DISPLAYSWARM_DUMP_OUT`: a file for the stream.
    #[cfg(target_os = "windows")]
    #[test]
    #[ignore]
    fn bench_bitrate_change_with_zero_copy() {
        use crate::capture::{windows::WindowsCapturer, windows_idd::IddSource, ScreenCapturer};
        use crate::display::virtual_monitor::VirtualMonitorProvider;
        use std::time::Instant;
        let _ = env_logger::builder().try_init();
        let (w, h) = (1600u32, 720u32);
        let mode = crate::display::model::Mode { width: w, height: h, refresh_mhz: 60_000 };
        let monitor = crate::display::windows_idd::IddProvider.add(mode).expect("monitor");
        std::thread::sleep(Duration::from_secs(1));
        let place = monitor.locate().expect("place");
        let _moving = crate::capture::windows_bench::Animation::start(place.region.x + 100, place.region.y);
        let mut cap = WindowsCapturer::from_source(Box::new(IddSource::new(&place, place.driver_frames.unwrap()).expect("source")), w, h, None);
        cap.set_gpu_frames(true);
        let mut enc = FfmpegEncoder::try_new("h264_qsv", w, h, 60, 20_000, None).expect("h264_qsv");
        let mut dump = std::env::var("DISPLAYSWARM_DUMP_OUT").ok().map(|p| std::fs::File::create(p).unwrap());
        let (mut worst, mut n) = (Duration::ZERO, 0u32);
        for (i, kbps) in [20_000u32, 9_000, 4_000, 16_000].into_iter().enumerate() {
            enc.set_bitrate(kbps);
            let (asked, mut changed, mut bytes) = (Instant::now(), None, 0usize);
            // Two seconds more at each bitrate, to see that it is kept.
            while changed.map_or(true, |t: Instant| t.elapsed() < Duration::from_secs(2)) {
                assert!(asked.elapsed() < Duration::from_secs(20), "the change to {kbps} never came");
                if i == 3 && enc.replacement.as_ref().is_some_and(|r| r.started.elapsed() > Duration::from_secs(4)) {
                    enc.request_keyframe(); // an increase waits for one
                }
                let Some(frame) = cap.next_frame(Duration::from_millis(100)).unwrap() else { continue };
                assert!(frame.gpu.is_some());
                let t = Instant::now();
                let out = enc.encode(&frame).expect("encode");
                n += 1;
                if n > 1 {
                    worst = worst.max(t.elapsed()); // the first one opens the encoder
                }
                for p in &out {
                    bytes += if changed.is_some() { p.data.len() } else { 0 };
                    if let Some(f) = &mut dump {
                        std::io::Write::write_all(f, &p.data).unwrap();
                    }
                }
                if changed.is_none() && enc.cfg.bitrate_kbps == kbps {
                    changed = Some(Instant::now());
                }
            }
            println!("-> {kbps} kbps after {} ms, then {} kbps; {n} frames so far, slowest {} ms", asked.elapsed().as_millis() - 2000, bytes * 8 / 2000, worst.as_millis());
        }
        assert!(enc.takes_gpu_frames() && enc.wzc.is_some(), "fell back to CPU frames");
        assert!(worst < Duration::from_millis(250), "a frame took {worst:?}");
    }

    /// What each Quick Sync mode does to the desktop: the compositor's frame
    /// rate while encoding 2000x1200 at 60 fps. Needs the hardware and a screen.
    #[cfg(target_os = "windows")]
    #[test]
    #[ignore]
    fn bench_desktop_smoothness_by_qsv_mode() {
        use std::sync::atomic::{AtomicBool, Ordering};
        use std::sync::Arc;
        use std::time::Instant;
        #[link(name = "dwmapi")]
        extern "system" {
            fn DwmFlush() -> i32;
        }
        let (w, h) = (2000u32, 1200u32);
        let len = nv12_len(w as usize, h as usize);
        // Noise that moves, so there is real motion to search for.
        let mut seed = 1u32;
        let noise: Vec<u8> = (0..len + 4096)
            .map(|i| {
                if i % 8 == 0 {
                    seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                }
                (seed >> 24) as u8
            })
            .collect();
        for low_power in [true, false, true, false] {
            let cfg = Config { codec: "h264_qsv", width: w, height: h, fps: 90, bitrate_kbps: 20_000, device: None, low_power, qp: Some(16) };
            let mut enc = match Inner::open(&cfg) {
                Ok(e) => e,
                Err(e) => {
                    println!("low_power {low_power}: does not open: {e}");
                    continue;
                }
            };
            let run = Arc::new(AtomicBool::new(true));
            let watch = {
                let run = run.clone();
                std::thread::spawn(move || {
                    let (start, mut last, mut gaps) = (Instant::now(), Instant::now(), Vec::new());
                    while run.load(Ordering::Relaxed) {
                        unsafe { DwmFlush() };
                        gaps.push(last.elapsed().as_secs_f64() * 1000.0);
                        last = Instant::now();
                    }
                    gaps.sort_by(f64::total_cmp);
                    (gaps.len() as f64 / start.elapsed().as_secs_f64(), gaps[gaps.len() * 95 / 100], *gaps.last().unwrap())
                })
            };
            let (start, mut n, mut busy) = (Instant::now(), 0u32, Duration::ZERO);
            while start.elapsed() < Duration::from_secs(8) {
                let off = (n as usize * 6) % 4096;
                let mut nv12 = noise[off..off + len].to_vec();
                let t = Instant::now();
                enc.encode(&cfg, &mut nv12, n as i64, n == 0).unwrap();
                busy += t.elapsed();
                n += 1;
                std::thread::sleep((start + Duration::from_micros(16_667) * n).saturating_duration_since(Instant::now()));
            }
            run.store(false, Ordering::Relaxed);
            let (fps, p95, worst) = watch.join().unwrap();
            println!(
                "low_power {low_power}: desktop {fps:.1} fps, 95% {p95:.0} ms, worst {worst:.0} ms | encoded {:.0} fps, {:.1} ms each",
                n as f64 / start.elapsed().as_secs_f64(),
                busy.as_secs_f64() * 1000.0 / n as f64
            );
        }
    }
}
