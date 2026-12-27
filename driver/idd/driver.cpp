// DisplaySwarm's virtual display driver (IddCx 1.4, UMDF 2.25, user mode).
//
// Each monitor is plugged in and out on its own through DeviceIoControl; the
// driver never has to restart to change a resolution. Windows hands every
// finished desktop frame to SwapChain::Loop, which copies it on the GPU into a
// texture the host opens by name (FrameRing). Nothing captures the screen.
#include <windows.h>
#include <bugcodes.h>
#include <wudfwdm.h>
#include <wdf.h>
#include <IddCx.h>
#include <avrt.h>
#include <sddl.h>
#include <d3d11_2.h>
#include <dxgi1_5.h>
#include <wrl.h>

#include <atomic>
#include <cwchar>
#include <memory>
#include <mutex>
#include <new>
#include <thread>
#include <vector>

#include "displayswarm_idd.h"

using Microsoft::WRL::ComPtr;

namespace {

std::atomic<UINT64> g_frames{0};
std::atomic<UINT32> g_swapchains{0};
std::atomic<UINT32> g_lastError{0};

struct ModeSpec {
    UINT32 width, height, num, den;
};

// Starts at the clock, so that names are new even while a host still holds
// textures of a driver process that is gone.
std::atomic<UINT32> g_generation{GetTickCount() | 1};

// The shared textures of one monitor and which of them is newest.
class FrameRing {
public:
    ~FrameRing() { Clear(); }

    // Copies `frame` into a texture the host is not reading and announces it.
    // Called from the swap chain's thread only.
    HRESULT Publish(ID3D11Device* device, ID3D11DeviceContext* context, ID3D11Texture2D* frame, LUID gpu) {
        D3D11_TEXTURE2D_DESC want = {};
        frame->GetDesc(&want);
        if (device != device_.Get() || want.Width != width_ || want.Height != height_ || want.Format != format_) {
            HRESULT hr = Build(device, want, gpu);
            if (FAILED(hr)) {
                Clear();
                return hr;
            }
        }
        // The host holds one texture at most, so one besides the newest is free.
        for (UINT32 k = 1; k < dsidd::kRingLength; k++) {
            const UINT32 i = (newest_ + k) % dsidd::kRingLength;
            // WAIT_TIMEOUT is a success code: only S_OK owns the texture.
            const HRESULT hr = locks_[i]->AcquireSync(0, 0);
            if (FAILED(hr)) return hr;
            if (hr != S_OK) continue;
            context->CopyResource(textures_[i].Get(), frame);
            const HRESULT released = locks_[i]->ReleaseSync(0);
            if (FAILED(released)) return released;
            newest_ = i;
            {
                std::lock_guard<std::mutex> guard(infoLock_);
                info_.index = i;
                info_.sequence++;
            }
            SetEvent(ready_);
            return S_OK;
        }
        return S_OK;
    }

    dsidd::FrameInfo Info() {
        std::lock_guard<std::mutex> guard(infoLock_);
        // Before the first frame there is nothing to open.
        dsidd::FrameInfo out = info_.sequence ? info_ : dsidd::FrameInfo{};
        out.version = dsidd::kProtocolVersion;
        out.size = sizeof(out);
        return out;
    }

private:
    void Clear() {
        {
            std::lock_guard<std::mutex> guard(infoLock_);
            info_ = {};
        }
        for (UINT32 i = 0; i < dsidd::kRingLength; i++) {
            locks_[i].Reset();
            textures_[i].Reset();
            if (handles_[i]) CloseHandle(handles_[i]);
            handles_[i] = nullptr;
        }
        if (ready_) CloseHandle(ready_);
        ready_ = nullptr;
        device_.Reset();
        width_ = height_ = 0;
    }

    HRESULT Build(ID3D11Device* device, const D3D11_TEXTURE2D_DESC& like, LUID gpu) {
        Clear();
        const UINT32 generation = ++g_generation;
        // The host runs as the signed-in user, the driver as LocalService.
        PSECURITY_DESCRIPTOR sd = nullptr;
        if (!ConvertStringSecurityDescriptorToSecurityDescriptorW(L"D:P(A;;GA;;;SY)(A;;GA;;;LS)(A;;GA;;;BA)(A;;GA;;;IU)",
                                                                  SDDL_REVISION_1, &sd, nullptr)) {
            return HRESULT_FROM_WIN32(GetLastError());
        }
        const std::unique_ptr<void, decltype(&LocalFree)> freeSd(sd, &LocalFree);
        SECURITY_ATTRIBUTES sa = {sizeof(sa), sd, FALSE};
        wchar_t name[64];
        swprintf_s(name, L"Global\\DisplaySwarmIdd-%u-ready", generation);
        ready_ = CreateEventW(&sa, FALSE, FALSE, name);
        const DWORD error = GetLastError();
        if (!ready_ || error == ERROR_ALREADY_EXISTS) return HRESULT_FROM_WIN32(error);

        D3D11_TEXTURE2D_DESC d = {};
        d.Width = like.Width;
        d.Height = like.Height;
        d.MipLevels = 1;
        d.ArraySize = 1;
        d.Format = like.Format;
        d.SampleDesc.Count = 1;
        d.Usage = D3D11_USAGE_DEFAULT;
        d.BindFlags = D3D11_BIND_SHADER_RESOURCE | D3D11_BIND_RENDER_TARGET;
        d.MiscFlags = D3D11_RESOURCE_MISC_SHARED_KEYEDMUTEX | D3D11_RESOURCE_MISC_SHARED_NTHANDLE;
        for (UINT32 i = 0; i < dsidd::kRingLength; i++) {
            HRESULT hr = device->CreateTexture2D(&d, nullptr, &textures_[i]);
            if (SUCCEEDED(hr)) hr = textures_[i].As(&locks_[i]);
            ComPtr<IDXGIResource1> shared;
            if (SUCCEEDED(hr)) hr = textures_[i].As(&shared);
            if (FAILED(hr)) return hr;
            swprintf_s(name, L"Global\\DisplaySwarmIdd-%u-%u", generation, i);
            hr = shared->CreateSharedHandle(&sa, DXGI_SHARED_RESOURCE_READ | DXGI_SHARED_RESOURCE_WRITE, name, &handles_[i]);
            if (FAILED(hr)) return hr;
        }
        device_ = device;
        width_ = like.Width;
        height_ = like.Height;
        format_ = like.Format;
        newest_ = 0;
        std::lock_guard<std::mutex> guard(infoLock_);
        info_.generation = generation;
        info_.width = like.Width;
        info_.height = like.Height;
        info_.render_luid_low = gpu.LowPart;
        info_.render_luid_high = gpu.HighPart;
        return S_OK;
    }

    ComPtr<ID3D11Device> device_;
    ComPtr<ID3D11Texture2D> textures_[dsidd::kRingLength];
    ComPtr<IDXGIKeyedMutex> locks_[dsidd::kRingLength];
    HANDLE handles_[dsidd::kRingLength] = {};  // keep the names alive
    HANDLE ready_ = nullptr;
    UINT width_ = 0, height_ = 0;
    DXGI_FORMAT format_ = DXGI_FORMAT_UNKNOWN;
    UINT32 newest_ = 0;
    std::mutex infoLock_;  // guards info_, read by GET_FRAME
    dsidd::FrameInfo info_ = {};
};

// Takes frames from one swap chain on its own thread until it is destroyed.
class SwapChain {
public:
    static std::unique_ptr<SwapChain> Start(IDDCX_SWAPCHAIN chain, LUID adapter, HANDLE frameReady, FrameRing& ring) {
        ComPtr<IDXGIFactory5> factory;
        ComPtr<IDXGIAdapter1> gpu;
        ComPtr<ID3D11Device> device;
        ComPtr<ID3D11DeviceContext> context;
        HRESULT hr = CreateDXGIFactory2(0, IID_PPV_ARGS(&factory));
        if (SUCCEEDED(hr)) hr = factory->EnumAdapterByLuid(adapter, IID_PPV_ARGS(&gpu));
        if (SUCCEEDED(hr)) {
            hr = D3D11CreateDevice(gpu.Get(), D3D_DRIVER_TYPE_UNKNOWN, nullptr, D3D11_CREATE_DEVICE_BGRA_SUPPORT, nullptr, 0,
                                   D3D11_SDK_VERSION, &device, nullptr, &context);
        }
        std::unique_ptr<SwapChain> self;
        if (SUCCEEDED(hr)) {
            self.reset(new (std::nothrow) SwapChain());
            if (self) self->stop_ = CreateEventW(nullptr, TRUE, FALSE, nullptr);
            if (!self || !self->stop_) hr = E_OUTOFMEMORY;
        }
        if (FAILED(hr)) {
            g_lastError = static_cast<UINT32>(hr);
            return nullptr;
        }
        self->chain_ = chain;
        self->frameReady_ = frameReady;
        self->device_ = device;
        self->context_ = context;
        self->gpu_ = adapter;
        self->ring_ = &ring;
        self->thread_ = std::thread([p = self.get()] { p->Run(); });
        return self;
    }

    ~SwapChain() {
        if (stop_) SetEvent(stop_);
        if (thread_.joinable()) thread_.join();
        if (stop_) CloseHandle(stop_);
    }

private:
    SwapChain() = default;

    void Run() {
        DWORD task = 0;
        HANDLE mmcss = AvSetMmThreadCharacteristicsW(L"Distribution", &task);
        HRESULT hr = Loop();
        if (FAILED(hr)) g_lastError = static_cast<UINT32>(hr);
        // Deleting the object tells Windows to hand out a new swap chain if the
        // monitor is still in use.
        WdfObjectDelete(reinterpret_cast<WDFOBJECT>(chain_));
        if (mmcss) AvRevertMmThreadCharacteristics(mmcss);
    }

    HRESULT Loop() {
        ComPtr<IDXGIDevice> dxgi;
        HRESULT hr = device_.As(&dxgi);
        if (FAILED(hr)) return hr;
        IDARG_IN_SWAPCHAINSETDEVICE set = {};
        set.pDevice = dxgi.Get();
        hr = IddCxSwapChainSetDevice(chain_, &set);
        if (FAILED(hr)) return hr;

        while (WaitForSingleObject(stop_, 0) != WAIT_OBJECT_0) {
            IDARG_OUT_RELEASEANDACQUIREBUFFER got = {};
            hr = IddCxSwapChainReleaseAndAcquireBuffer(chain_, &got);
            if (hr == E_PENDING) {
                HANDLE waits[] = {stop_, frameReady_};
                DWORD w = WaitForMultipleObjects(2, waits, FALSE, 100);
                if (w == WAIT_OBJECT_0) return S_OK;
                if (w == WAIT_FAILED) return HRESULT_FROM_WIN32(GetLastError());
                continue;
            }
            if (FAILED(hr)) return hr;
            // The surface comes with a reference that has to be dropped before
            // the next acquire.
            ComPtr<IDXGIResource> surface;
            surface.Attach(got.MetaData.pSurface);
            ComPtr<ID3D11Texture2D> frame;
            hr = surface ? surface.As(&frame) : E_POINTER;
            if (SUCCEEDED(hr)) hr = ring_->Publish(device_.Get(), context_.Get(), frame.Get(), gpu_);
            // A lost GPU needs a new swap chain; anything else costs this frame only.
            if (FAILED(hr)) {
                g_lastError = static_cast<UINT32>(hr);
                if (FAILED(device_->GetDeviceRemovedReason())) return hr;
            }
            frame.Reset();
            surface.Reset();
            hr = IddCxSwapChainFinishedProcessingFrame(chain_);
            if (FAILED(hr)) return hr;
            g_frames++;
        }
        return S_OK;
    }

    IDDCX_SWAPCHAIN chain_ = nullptr;
    HANDLE frameReady_ = nullptr;  // owned by the swap chain
    HANDLE stop_ = nullptr;
    ComPtr<ID3D11Device> device_;
    ComPtr<ID3D11DeviceContext> context_;
    LUID gpu_ = {};
    FrameRing* ring_ = nullptr;  // the monitor's; outlives this
    std::thread thread_;
};

struct Monitor {
    std::vector<ModeSpec> modes;  // the first is the preferred one; fixed once created
    FrameRing ring;                        // before the swap chain that writes to it
    std::unique_ptr<SwapChain> swapchain;
};

struct MonitorContext {
    Monitor* monitor;
};
WDF_DECLARE_CONTEXT_TYPE(MonitorContext);

struct Slot {
    IDDCX_MONITOR object = nullptr;
    UINT32 id = 0;
    UINT64 owner = 0;
};

struct Device {
    std::mutex lock;  // guards everything below
    IDDCX_ADAPTER adapter = nullptr;
    bool ready = false;
    UINT32 nextId = 1;
    Slot slots[dsidd::kMaxMonitors];
    ULONGLONG lastRequest = 0;
};

struct DeviceContext {
    Device* device;
};
WDF_DECLARE_CONTEXT_TYPE(DeviceContext);

struct AdapterContext {
    Device* device;
};
WDF_DECLARE_CONTEXT_TYPE(AdapterContext);

struct TimerContext {
    Device* device;
};
WDF_DECLARE_CONTEXT_TYPE(TimerContext);

void FillSignal(DISPLAYCONFIG_VIDEO_SIGNAL_INFO& s, const ModeSpec& m, bool monitorMode) {
    s = {};
    s.totalSize.cx = s.activeSize.cx = m.width;
    s.totalSize.cy = s.activeSize.cy = m.height;
    // Monitor modes must leave the divider 0, target modes must not.
    s.AdditionalSignalInfo.vSyncFreqDivider = monitorMode ? 0 : 1;
    s.AdditionalSignalInfo.videoStandard = 255;
    s.vSyncFreq.Numerator = m.num;
    s.vSyncFreq.Denominator = m.den;
    s.hSyncFreq.Numerator = m.num * m.height;
    s.hSyncFreq.Denominator = m.den;
    s.scanLineOrdering = DISPLAYCONFIG_SCANLINE_ORDERING_PROGRESSIVE;
    s.pixelRate = static_cast<UINT64>(m.num) * m.width * m.height / m.den;
}

// Unplugs slot `s`. Call with the lock held.
void Unplug(Slot& s) {
    if (!s.object) return;
    IDDCX_MONITOR gone = s.object;
    s = Slot{};
    // Departure takes the swap chain away and deletes the object.
    (void)IddCxMonitorDeparture(gone);
}

NTSTATUS Plug(Device& d, const dsidd::AddMonitor& in, dsidd::MonitorReply& out) {
    if (!d.ready) return STATUS_DEVICE_NOT_READY;
    // One monitor per owner: a host that restarted gets a fresh one.
    for (Slot& s : d.slots) {
        if (s.object && s.owner == in.owner_tag) Unplug(s);
    }
    UINT32 index = 0;
    while (index < dsidd::kMaxMonitors && d.slots[index].object) index++;
    if (index == dsidd::kMaxMonitors) return STATUS_INSUFFICIENT_RESOURCES;

    std::unique_ptr<Monitor> m(new (std::nothrow) Monitor());
    if (!m) return STATUS_NO_MEMORY;
    m->modes.push_back({in.width, in.height, in.refresh_num, in.refresh_den});
    for (ModeSpec f : {ModeSpec{1920, 1080, 60, 1}, ModeSpec{1280, 720, 60, 1}}) {
        if (f.width != in.width || f.height != in.height) m->modes.push_back(f);
    }

    WDF_OBJECT_ATTRIBUTES attr;
    WDF_OBJECT_ATTRIBUTES_INIT_CONTEXT_TYPE(&attr, MonitorContext);
    attr.EvtCleanupCallback = [](WDFOBJECT o) {
        MonitorContext* c = WdfObjectGet_MonitorContext(o);
        delete c->monitor;
        c->monitor = nullptr;
    };
    IDDCX_MONITOR_INFO info = {};
    info.Size = sizeof(info);
    info.MonitorType = DISPLAYCONFIG_OUTPUT_TECHNOLOGY_INDIRECT_WIRED;
    info.ConnectorIndex = index;
    info.MonitorDescription.Size = sizeof(info.MonitorDescription);
    info.MonitorDescription.Type = IDDCX_MONITOR_DESCRIPTION_TYPE_EDID;
    info.MonitorDescription.DataSize = 0;  // no EDID: the modes come from the callbacks
    info.MonitorDescription.pData = nullptr;
    // Stable per device, so Windows remembers where the user put this screen.
    info.MonitorContainerId = dsidd::kInterfaceGuid;
    for (int i = 0; i < 8; i++) info.MonitorContainerId.Data4[i] ^= static_cast<BYTE>(in.owner_tag >> (i * 8));

    IDARG_IN_MONITORCREATE create = {};
    create.ObjectAttributes = &attr;
    create.pMonitorInfo = &info;
    IDARG_OUT_MONITORCREATE created = {};
    NTSTATUS st = IddCxMonitorCreate(d.adapter, &create, &created);
    if (!NT_SUCCESS(st)) return st;
    WdfObjectGet_MonitorContext(created.MonitorObject)->monitor = m.release();

    IDARG_OUT_MONITORARRIVAL arrival = {};
    st = IddCxMonitorArrival(created.MonitorObject, &arrival);
    if (!NT_SUCCESS(st)) {
        WdfObjectDelete(reinterpret_cast<WDFOBJECT>(created.MonitorObject));
        return st;
    }
    d.slots[index].object = created.MonitorObject;
    d.slots[index].id = d.nextId++;
    d.slots[index].owner = in.owner_tag;
    out = {dsidd::kProtocolVersion, sizeof(out), d.slots[index].id, index,
           arrival.OsAdapterLuid.LowPart, arrival.OsAdapterLuid.HighPart, arrival.OsTargetId, 0};
    return STATUS_SUCCESS;
}

template <typename T>
NTSTATUS Input(WDFREQUEST r, T& v) {
    void* p = nullptr;
    NTSTATUS st = WdfRequestRetrieveInputBuffer(r, sizeof(T), &p, nullptr);
    if (!NT_SUCCESS(st)) return st;
    // Copied out first: input and output share one buffer.
    memcpy(&v, p, sizeof(T));
    return v.version == dsidd::kProtocolVersion && v.size == sizeof(T) ? STATUS_SUCCESS : STATUS_REVISION_MISMATCH;
}

template <typename T>
NTSTATUS Output(WDFREQUEST r, const T& v) {
    void* p = nullptr;
    NTSTATUS st = WdfRequestRetrieveOutputBuffer(r, sizeof(T), &p, nullptr);
    if (NT_SUCCESS(st)) memcpy(p, &v, sizeof(T));
    return st;
}

bool ValidMode(const dsidd::AddMonitor& a) {
    if (a.width < 320 || a.height < 240 || a.width > 7680 || a.height > 7680 || a.width % 2 || a.height % 2) return false;
    if (a.refresh_den == 0 || a.refresh_den > 1001 || a.refresh_num > 500000) return false;
    const UINT32 hz = a.refresh_num / a.refresh_den;
    return hz >= 20 && hz <= 240;
}

}  // namespace

EVT_WDF_DRIVER_DEVICE_ADD EvtDeviceAdd;
EVT_WDF_DEVICE_D0_ENTRY EvtD0Entry;
EVT_WDF_TIMER EvtWatchdog;

static VOID EvtIoControl(WDFDEVICE device, WDFREQUEST request, size_t outLen, size_t, ULONG code) {
    Device& d = *WdfObjectGet_DeviceContext(device)->device;
    NTSTATUS st = STATUS_INVALID_DEVICE_REQUEST;
    ULONG_PTR written = 0;
    std::lock_guard<std::mutex> guard(d.lock);
    d.lastRequest = GetTickCount64();
    switch (code) {
        case dsidd::kIoctlAddMonitor: {
            dsidd::AddMonitor in = {};
            dsidd::MonitorReply out = {};
            st = Input(request, in);
            if (NT_SUCCESS(st) && !ValidMode(in)) st = STATUS_INVALID_PARAMETER;
            if (NT_SUCCESS(st) && outLen < sizeof(out)) st = STATUS_BUFFER_TOO_SMALL;
            if (NT_SUCCESS(st)) st = Plug(d, in, out);
            if (NT_SUCCESS(st)) st = Output(request, out);
            if (NT_SUCCESS(st)) written = sizeof(out);
            break;
        }
        case dsidd::kIoctlRemoveMonitor: {
            dsidd::MonitorRef in = {};
            st = Input(request, in);
            if (!NT_SUCCESS(st)) break;
            st = STATUS_NOT_FOUND;
            for (Slot& s : d.slots) {
                if (s.object && s.id == in.monitor_id) {
                    Unplug(s);
                    st = STATUS_SUCCESS;
                }
            }
            break;
        }
        case dsidd::kIoctlGetInfo: {
            IDARG_OUT_GETVERSION v = {};
            (void)IddCxGetVersion(&v);
            dsidd::DriverInfo out = {dsidd::kProtocolVersion, sizeof(out), dsidd::kDriverVersion, v.IddCxVersion, dsidd::kMaxMonitors, 0};
            for (Slot& s : d.slots) out.live_monitors += s.object ? 1 : 0;
            st = Output(request, out);
            if (NT_SUCCESS(st)) written = sizeof(out);
            break;
        }
        case dsidd::kIoctlSetRenderAdapter: {
            dsidd::SetRenderAdapter in = {};
            st = Input(request, in);
            if (NT_SUCCESS(st) && !d.ready) st = STATUS_DEVICE_NOT_READY;
            if (!NT_SUCCESS(st)) break;
            IDARG_IN_ADAPTERSETRENDERADAPTER set = {};
            set.PreferredRenderAdapter.LowPart = in.luid_low;
            set.PreferredRenderAdapter.HighPart = in.luid_high;
            IddCxAdapterSetRenderAdapter(d.adapter, &set);
            break;
        }
        case dsidd::kIoctlGetFrame: {
            dsidd::MonitorRef in = {};
            st = Input(request, in);
            if (!NT_SUCCESS(st)) break;
            st = STATUS_NOT_FOUND;
            for (Slot& s : d.slots) {
                if (s.object && s.id == in.monitor_id) st = Output(request, WdfObjectGet_MonitorContext(s.object)->monitor->ring.Info());
            }
            if (NT_SUCCESS(st)) written = sizeof(dsidd::FrameInfo);
            break;
        }
        case dsidd::kIoctlGetStats: {
            dsidd::DriverStats out = {dsidd::kProtocolVersion, sizeof(out), g_frames, g_swapchains, g_lastError};
            st = Output(request, out);
            if (NT_SUCCESS(st)) written = sizeof(out);
            break;
        }
    }
    WdfRequestCompleteWithInformation(request, st, written);
}

VOID EvtWatchdog(WDFTIMER timer) {
    Device& d = *WdfObjectGet_TimerContext(timer)->device;
    std::lock_guard<std::mutex> guard(d.lock);
    if (GetTickCount64() - d.lastRequest < dsidd::kHostTimeoutMs) return;
    for (Slot& s : d.slots) Unplug(s);
}

static NTSTATUS EvtAdapterInitFinished(IDDCX_ADAPTER adapter, const IDARG_IN_ADAPTER_INIT_FINISHED* in) {
    Device& d = *WdfObjectGet_AdapterContext(adapter)->device;
    std::lock_guard<std::mutex> guard(d.lock);
    d.adapter = adapter;
    d.ready = NT_SUCCESS(in->AdapterInitStatus);
    return STATUS_SUCCESS;
}

static NTSTATUS EvtCommitModes(IDDCX_ADAPTER, const IDARG_IN_COMMITMODES*) {
    return STATUS_SUCCESS;  // nothing to program: there is no hardware
}

static NTSTATUS EvtParseDescription(const IDARG_IN_PARSEMONITORDESCRIPTION*, IDARG_OUT_PARSEMONITORDESCRIPTION* out) {
    *out = {};
    return STATUS_INVALID_PARAMETER;  // our monitors have no EDID to parse
}

static NTSTATUS EvtDefaultModes(IDDCX_MONITOR monitor, const IDARG_IN_GETDEFAULTDESCRIPTIONMODES* in,
                                IDARG_OUT_GETDEFAULTDESCRIPTIONMODES* out) {
    const std::vector<ModeSpec>& modes = WdfObjectGet_MonitorContext(monitor)->monitor->modes;
    const UINT count = static_cast<UINT>(modes.size());
    out->DefaultMonitorModeBufferOutputCount = count;
    out->PreferredMonitorModeIdx = 0;
    if (in->DefaultMonitorModeBufferInputCount == 0) return STATUS_SUCCESS;  // asking for the count
    if (in->DefaultMonitorModeBufferInputCount < count) return STATUS_BUFFER_TOO_SMALL;
    for (UINT i = 0; i < count; i++) {
        IDDCX_MONITOR_MODE& m = in->pDefaultMonitorModes[i];
        m = {};
        m.Size = sizeof(m);
        m.Origin = IDDCX_MONITOR_MODE_ORIGIN_DRIVER;
        FillSignal(m.MonitorVideoSignalInfo, modes[i], true);
    }
    return STATUS_SUCCESS;
}

static NTSTATUS EvtTargetModes(IDDCX_MONITOR monitor, const IDARG_IN_QUERYTARGETMODES* in, IDARG_OUT_QUERYTARGETMODES* out) {
    const std::vector<ModeSpec>& modes = WdfObjectGet_MonitorContext(monitor)->monitor->modes;
    const UINT count = static_cast<UINT>(modes.size());
    out->TargetModeBufferOutputCount = count;
    if (in->TargetModeBufferInputCount == 0) return STATUS_SUCCESS;
    if (in->TargetModeBufferInputCount < count) return STATUS_BUFFER_TOO_SMALL;
    for (UINT i = 0; i < count; i++) {
        IDDCX_TARGET_MODE& t = in->pTargetModes[i];
        t = {};
        t.Size = sizeof(t);
        FillSignal(t.TargetVideoSignalInfo.targetVideoSignalInfo, modes[i], false);
    }
    return STATUS_SUCCESS;
}

static NTSTATUS EvtAssignSwapChain(IDDCX_MONITOR monitor, const IDARG_IN_SETSWAPCHAIN* in) {
    Monitor& m = *WdfObjectGet_MonitorContext(monitor)->monitor;
    m.swapchain.reset();
    g_swapchains++;
    m.swapchain = SwapChain::Start(in->hSwapChain, in->RenderAdapterLuid, in->hNextSurfaceAvailable, m.ring);
    // No device on that GPU: give the swap chain up, Windows offers another.
    if (!m.swapchain) WdfObjectDelete(reinterpret_cast<WDFOBJECT>(in->hSwapChain));
    return STATUS_SUCCESS;
}

static NTSTATUS EvtUnassignSwapChain(IDDCX_MONITOR monitor) {
    WdfObjectGet_MonitorContext(monitor)->monitor->swapchain.reset();
    return STATUS_SUCCESS;
}

NTSTATUS EvtD0Entry(WDFDEVICE device, WDF_POWER_DEVICE_STATE) {
    Device* d = WdfObjectGet_DeviceContext(device)->device;
    {
        std::lock_guard<std::mutex> guard(d->lock);
        if (d->adapter) return STATUS_SUCCESS;  // back from sleep: the adapter is still there
    }
    IDDCX_ENDPOINT_VERSION version = {};
    version.Size = sizeof(version);
    version.MajorVer = 1;
    IDDCX_ADAPTER_CAPS caps = {};
    caps.Size = sizeof(caps);
    caps.MaxMonitorsSupported = dsidd::kMaxMonitors;
    caps.EndPointDiagnostics.Size = sizeof(caps.EndPointDiagnostics);
    caps.EndPointDiagnostics.GammaSupport = IDDCX_FEATURE_IMPLEMENTATION_NONE;
    caps.EndPointDiagnostics.TransmissionType = IDDCX_TRANSMISSION_TYPE_WIRED_OTHER;
    caps.EndPointDiagnostics.pEndPointFriendlyName = L"DisplaySwarm Virtual Display";
    caps.EndPointDiagnostics.pEndPointManufacturerName = L"DisplaySwarm";
    caps.EndPointDiagnostics.pEndPointModelName = L"DisplaySwarm Virtual Display";
    caps.EndPointDiagnostics.pFirmwareVersion = &version;
    caps.EndPointDiagnostics.pHardwareVersion = &version;

    WDF_OBJECT_ATTRIBUTES attr;
    WDF_OBJECT_ATTRIBUTES_INIT_CONTEXT_TYPE(&attr, AdapterContext);
    IDARG_IN_ADAPTER_INIT init = {};
    init.WdfDevice = device;
    init.pCaps = &caps;
    init.ObjectAttributes = &attr;
    IDARG_OUT_ADAPTER_INIT out = {};
    // Holding the lock keeps EvtAdapterInitFinished, which may run on another
    // thread at once, from reading the context before it is filled in.
    std::lock_guard<std::mutex> guard(d->lock);
    NTSTATUS st = IddCxAdapterInitAsync(&init, &out);
    if (NT_SUCCESS(st)) {
        d->adapter = out.AdapterObject;
        WdfObjectGet_AdapterContext(out.AdapterObject)->device = d;
    }
    return st;
}

NTSTATUS EvtDeviceAdd(WDFDRIVER, PWDFDEVICE_INIT init) {
    WDF_PNPPOWER_EVENT_CALLBACKS power;
    WDF_PNPPOWER_EVENT_CALLBACKS_INIT(&power);
    power.EvtDeviceD0Entry = EvtD0Entry;
    WdfDeviceInitSetPnpPowerEventCallbacks(init, &power);

    IDD_CX_CLIENT_CONFIG config;
    IDD_CX_CLIENT_CONFIG_INIT(&config);
    config.EvtIddCxDeviceIoControl = EvtIoControl;
    config.EvtIddCxAdapterInitFinished = EvtAdapterInitFinished;
    config.EvtIddCxAdapterCommitModes = EvtCommitModes;
    config.EvtIddCxParseMonitorDescription = EvtParseDescription;
    config.EvtIddCxMonitorGetDefaultDescriptionModes = EvtDefaultModes;
    config.EvtIddCxMonitorQueryTargetModes = EvtTargetModes;
    config.EvtIddCxMonitorAssignSwapChain = EvtAssignSwapChain;
    config.EvtIddCxMonitorUnassignSwapChain = EvtUnassignSwapChain;
    NTSTATUS st = IddCxDeviceInitConfig(init, &config);
    if (!NT_SUCCESS(st)) return st;

    WDF_OBJECT_ATTRIBUTES attr;
    WDF_OBJECT_ATTRIBUTES_INIT_CONTEXT_TYPE(&attr, DeviceContext);
    attr.EvtCleanupCallback = [](WDFOBJECT o) {
        DeviceContext* c = WdfObjectGet_DeviceContext(o);
        delete c->device;
        c->device = nullptr;
    };
    WDFDEVICE device = nullptr;
    st = WdfDeviceCreate(&init, &attr, &device);
    if (!NT_SUCCESS(st)) return st;
    Device* d = new (std::nothrow) Device();
    if (!d) return STATUS_NO_MEMORY;
    d->lastRequest = GetTickCount64();
    WdfObjectGet_DeviceContext(device)->device = d;

    st = WdfDeviceCreateDeviceInterface(device, &dsidd::kInterfaceGuid, nullptr);
    if (!NT_SUCCESS(st)) return st;
    st = IddCxDeviceInitialize(device);
    if (!NT_SUCCESS(st)) return st;

    WDF_TIMER_CONFIG timerConfig;
    WDF_TIMER_CONFIG_INIT_PERIODIC(&timerConfig, EvtWatchdog, 2000);
    WDF_OBJECT_ATTRIBUTES_INIT_CONTEXT_TYPE(&attr, TimerContext);
    attr.ParentObject = device;
    WDFTIMER timer = nullptr;
    st = WdfTimerCreate(&timerConfig, &attr, &timer);
    if (!NT_SUCCESS(st)) return st;
    WdfObjectGet_TimerContext(timer)->device = d;
    WdfTimerStart(timer, WDF_REL_TIMEOUT_IN_MS(2000));
    return STATUS_SUCCESS;
}

extern "C" NTSTATUS DriverEntry(PDRIVER_OBJECT driver, PUNICODE_STRING path) {
    WDF_DRIVER_CONFIG config;
    WDF_DRIVER_CONFIG_INIT(&config, EvtDeviceAdd);
    return WdfDriverCreate(driver, path, WDF_NO_OBJECT_ATTRIBUTES, &config, WDF_NO_HANDLE);
}
