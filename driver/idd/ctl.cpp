// Control tool for the DisplaySwarm display driver.
//   displayswarm-idd-ctl install <inf>      create the device and install the driver (administrator)
//   displayswarm-idd-ctl uninstall          remove the device (administrator)
//   displayswarm-idd-ctl info               ask the driver for its version
//   displayswarm-idd-ctl add W H HZ SECS    plug a monitor in for SECS seconds
#include <windows.h>
#include <setupapi.h>
#include <newdev.h>
#include <initguid.h>
#include <devguid.h>

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include "displayswarm_idd.h"

static const wchar_t kHardwareId[] = L"Root\\DisplaySwarmIdd";
static HANDLE g_stop;

static int Fail(const char* what) {
    const DWORD e = GetLastError();
    printf("ERROR: %s failed: %lu (0x%08lX)\n", what, e, e);
    return 1;
}

// Calls `f` for each of our devices; returns how many there are.
template <typename F>
static int ForEachDevice(F f) {
    HDEVINFO set = SetupDiGetClassDevsW(&GUID_DEVCLASS_DISPLAY, L"ROOT", nullptr, 0);
    if (set == INVALID_HANDLE_VALUE) return 0;
    int n = 0;
    SP_DEVINFO_DATA dev = {sizeof(dev)};
    for (DWORD i = 0; SetupDiEnumDeviceInfo(set, i, &dev); i++) {
        wchar_t ids[512] = {};  // a list of strings; two spare zeros end it
        if (!SetupDiGetDeviceRegistryPropertyW(set, &dev, SPDRP_HARDWAREID, nullptr, reinterpret_cast<BYTE*>(ids),
                                               sizeof(ids) - 2 * sizeof(wchar_t), nullptr)) {
            continue;
        }
        for (const wchar_t* p = ids; *p; p += wcslen(p) + 1) {
            if (_wcsicmp(p, kHardwareId) == 0) {
                n++;
                f(set, dev);
                break;
            }
        }
    }
    SetupDiDestroyDeviceInfoList(set);
    return n;
}

static int Uninstall() {
    bool reboot = false, ok = true;
    const int n = ForEachDevice([&](HDEVINFO set, SP_DEVINFO_DATA& dev) {
        BOOL r = FALSE;
        if (!DiUninstallDevice(nullptr, set, &dev, 0, &r)) {
            Fail("DiUninstallDevice");
            ok = false;
        }
        reboot |= r != FALSE;
    });
    printf("devices found: %d%s\n", n, reboot ? " (restart needed to finish)" : "");
    return ok ? 0 : 1;
}

static int Install(const wchar_t* inf) {
    wchar_t full[MAX_PATH];
    if (!GetFullPathNameW(inf, MAX_PATH, full, nullptr)) return Fail("GetFullPathName");
    bool created = false;
    if (ForEachDevice([](HDEVINFO, SP_DEVINFO_DATA&) {}) == 0) {
        HDEVINFO set = SetupDiCreateDeviceInfoList(&GUID_DEVCLASS_DISPLAY, nullptr);
        if (set == INVALID_HANDLE_VALUE) return Fail("SetupDiCreateDeviceInfoList");
        SP_DEVINFO_DATA dev = {sizeof(dev)};
        wchar_t ids[64] = {};
        wcscpy_s(ids, 62, kHardwareId);
        const DWORD bytes = static_cast<DWORD>((wcslen(ids) + 2) * sizeof(wchar_t));
        const bool ok = SetupDiCreateDeviceInfoW(set, L"DISPLAY", &GUID_DEVCLASS_DISPLAY, nullptr, nullptr, DICD_GENERATE_ID, &dev) &&
                        SetupDiSetDeviceRegistryPropertyW(set, &dev, SPDRP_HARDWAREID, reinterpret_cast<BYTE*>(ids), bytes) &&
                        SetupDiCallClassInstaller(DIF_REGISTERDEVICE, set, &dev);
        if (!ok) {
            Fail("creating the device");
            SetupDiDestroyDeviceInfoList(set);
            return 1;
        }
        SetupDiDestroyDeviceInfoList(set);
        created = true;
    }
    BOOL reboot = FALSE;
    if (!UpdateDriverForPlugAndPlayDevicesW(nullptr, kHardwareId, full, INSTALLFLAG_FORCE, &reboot)) {
        Fail("UpdateDriverForPlugAndPlayDevices");
        if (created) Uninstall();  // no driverless device left behind
        return 1;
    }
    printf("driver installed%s\n", reboot ? " (restart needed to finish)" : "");
    return 0;
}

static HANDLE Open() {
    HDEVINFO set = SetupDiGetClassDevsW(&dsidd::kInterfaceGuid, nullptr, nullptr, DIGCF_PRESENT | DIGCF_DEVICEINTERFACE);
    if (set == INVALID_HANDLE_VALUE) return INVALID_HANDLE_VALUE;
    HANDLE h = INVALID_HANDLE_VALUE;
    DWORD error = ERROR_FILE_NOT_FOUND;
    SP_DEVICE_INTERFACE_DATA itf = {sizeof(itf)};
    if (SetupDiEnumDeviceInterfaces(set, nullptr, &dsidd::kInterfaceGuid, 0, &itf)) {
        DWORD size = 0;
        SetupDiGetDeviceInterfaceDetailW(set, &itf, nullptr, 0, &size, nullptr);
        std::vector<BYTE> buf(size);
        auto* detail = reinterpret_cast<SP_DEVICE_INTERFACE_DETAIL_DATA_W*>(buf.data());
        if (size >= sizeof(*detail)) {
            detail->cbSize = sizeof(*detail);
            if (SetupDiGetDeviceInterfaceDetailW(set, &itf, detail, size, nullptr, nullptr)) {
                h = CreateFileW(detail->DevicePath, GENERIC_READ | GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE, nullptr,
                                OPEN_EXISTING, 0, nullptr);
            }
            error = GetLastError();
        }
    }
    SetupDiDestroyDeviceInfoList(set);
    if (h == INVALID_HANDLE_VALUE) SetLastError(error);
    return h;
}

template <typename Out>
static bool Query(HANDLE h, DWORD code, Out& out) {
    DWORD got = 0;
    return DeviceIoControl(h, code, nullptr, 0, &out, sizeof(out), &got, nullptr) && got == sizeof(out);
}

static int Info() {
    HANDLE h = Open();
    if (h == INVALID_HANDLE_VALUE) return Fail("opening the driver");
    dsidd::DriverInfo i = {};
    const bool ok = Query(h, dsidd::kIoctlGetInfo, i);
    if (ok) {
        printf("driver %u, protocol %u, IddCx 0x%X, monitors %u of %u\n", i.driver_version, i.version, i.iddcx_version,
               i.live_monitors, i.max_monitors);
    } else {
        Fail("GET_INFO");
    }
    CloseHandle(h);
    return ok ? 0 : 1;
}

static BOOL WINAPI OnCtrl(DWORD) {
    SetEvent(g_stop);
    return TRUE;
}

static int Add(UINT32 w, UINT32 h, UINT32 hz, UINT32 secs) {
    HANDLE d = Open();
    if (d == INVALID_HANDLE_VALUE) return Fail("opening the driver");
    g_stop = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    SetConsoleCtrlHandler(OnCtrl, TRUE);
    dsidd::AddMonitor a = {dsidd::kProtocolVersion, sizeof(a), w, h, hz, 1, 0x6473746573740001ull};
    dsidd::MonitorReply r = {};
    DWORD got = 0;
    if (!DeviceIoControl(d, dsidd::kIoctlAddMonitor, &a, sizeof(a), &r, sizeof(r), &got, nullptr)) {
        Fail("ADD_MONITOR");
        CloseHandle(d);
        return 1;
    }
    printf("monitor %u added (connector %u), %ux%u@%u, for %u s\n", r.monitor_id, r.connector_index, w, h, hz, secs);
    fflush(stdout);
    UINT64 last = 0;
    const ULONGLONG end = GetTickCount64() + secs * 1000ull;
    while (GetTickCount64() < end && WaitForSingleObject(g_stop, 2000) == WAIT_TIMEOUT) {
        dsidd::DriverStats s = {};
        if (!Query(d, dsidd::kIoctlGetStats, s)) {
            Fail("GET_STATS");
            break;
        }
        printf("frames %llu (%.0f/s), swap chains %u, last error 0x%08X\n", s.frames, (s.frames - last) / 2.0, s.swapchains, s.last_error);
        fflush(stdout);
        last = s.frames;
    }
    dsidd::MonitorRef rm = {dsidd::kProtocolVersion, sizeof(rm), r.monitor_id, 0};
    const bool ok = DeviceIoControl(d, dsidd::kIoctlRemoveMonitor, &rm, sizeof(rm), nullptr, 0, &got, nullptr) != 0;
    if (ok) printf("monitor removed\n");
    else Fail("REMOVE_MONITOR");
    CloseHandle(d);
    return ok ? 0 : 1;
}

int wmain(int argc, wchar_t** argv) {
    const std::wstring cmd = argc > 1 ? argv[1] : L"";
    if (cmd == L"install" && argc == 3) return Install(argv[2]);
    if (cmd == L"uninstall") return Uninstall();
    if (cmd == L"info") return Info();
    if (cmd == L"add" && argc == 6) return Add(_wtoi(argv[2]), _wtoi(argv[3]), _wtoi(argv[4]), _wtoi(argv[5]));
    printf("usage: displayswarm-idd-ctl install <inf> | uninstall | info | add W H HZ SECS\n");
    return 2;
}
