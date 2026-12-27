// The control contract between the host and the DisplaySwarm display driver.
// Mirrors `idd_contract` in host/src/display/virtual_monitor.rs: same numbers,
// sizes and field order. Change both together.
#pragma once
#include <windows.h>
#include <winioctl.h>

namespace dsidd {

// {6c1b3c8e-5f1a-4d0b-9a57-3e0d6a8f2b10}
static const GUID kInterfaceGuid = {0x6c1b3c8e, 0x5f1a, 0x4d0b, {0x9a, 0x57, 0x3e, 0x0d, 0x6a, 0x8f, 0x2b, 0x10}};
constexpr UINT32 kProtocolVersion = 2;
constexpr UINT32 kDriverVersion = 2;
constexpr UINT32 kMaxMonitors = 4;
// Monitors are unplugged when no request of any kind arrives for this long, so
// a host that crashed leaves no ghost monitor. GET_INFO is the keep-alive.
constexpr UINT32 kHostTimeoutMs = 10000;

constexpr DWORD kIoctlAddMonitor = CTL_CODE(FILE_DEVICE_VIDEO, 0x900, METHOD_BUFFERED, FILE_READ_DATA | FILE_WRITE_DATA);
constexpr DWORD kIoctlRemoveMonitor = CTL_CODE(FILE_DEVICE_VIDEO, 0x901, METHOD_BUFFERED, FILE_READ_DATA | FILE_WRITE_DATA);
constexpr DWORD kIoctlGetInfo = CTL_CODE(FILE_DEVICE_VIDEO, 0x902, METHOD_BUFFERED, FILE_READ_DATA);
constexpr DWORD kIoctlGetStats = CTL_CODE(FILE_DEVICE_VIDEO, 0x903, METHOD_BUFFERED, FILE_READ_DATA);
// In: SetRenderAdapter. Which GPU Windows draws the monitors on (the encoder's).
constexpr DWORD kIoctlSetRenderAdapter = CTL_CODE(FILE_DEVICE_VIDEO, 0x904, METHOD_BUFFERED, FILE_READ_DATA | FILE_WRITE_DATA);
// In: MonitorRef. Out: FrameInfo, the newest frame of that monitor.
constexpr DWORD kIoctlGetFrame = CTL_CODE(FILE_DEVICE_VIDEO, 0x905, METHOD_BUFFERED, FILE_READ_DATA);

// Frames are BGRA textures shared by name, each with a keyed mutex (key 0):
//   Global\DisplaySwarmIdd-<generation>-<index>   index 0..kRingLength-1
//   Global\DisplaySwarmIdd-<generation>-ready     auto-reset event, set per frame
// A new generation means new textures (mode change, new swap chain).
constexpr UINT32 kRingLength = 3;

struct AddMonitor {
    UINT32 version, size, width, height, refresh_num, refresh_den;
    UINT64 owner_tag;
};
struct MonitorRef {
    UINT32 version, size, monitor_id, reserved;
};
struct MonitorReply {
    UINT32 version, size, monitor_id, connector_index;
    UINT32 adapter_luid_low;  // with target_id: the monitor in QueryDisplayConfig
    INT32 adapter_luid_high;
    UINT32 target_id, reserved;
};
struct SetRenderAdapter {
    UINT32 version, size, luid_low;
    INT32 luid_high;
};
struct FrameInfo {
    UINT32 version, size;
    UINT32 generation;  // 0: no frame yet
    UINT32 index;
    UINT64 sequence;
    UINT32 width, height;
    UINT32 render_luid_low;  // the GPU the textures are on
    INT32 render_luid_high;
};
struct DriverInfo {
    UINT32 version, size, driver_version, iddcx_version, max_monitors, live_monitors;
};
// Totals over all monitors since the driver started.
struct DriverStats {
    UINT32 version, size;
    UINT64 frames;      // frames taken from Windows
    UINT32 swapchains;  // swap chains handed to the driver
    UINT32 last_error;  // last HRESULT that ended a swap chain, 0 if none
};
static_assert(sizeof(AddMonitor) == 32 && sizeof(MonitorRef) == 16 && sizeof(MonitorReply) == 32, "wire size");
static_assert(sizeof(DriverInfo) == 24 && sizeof(DriverStats) == 24, "wire size");
static_assert(sizeof(SetRenderAdapter) == 16 && sizeof(FrameInfo) == 40, "wire size");

}  // namespace dsidd
