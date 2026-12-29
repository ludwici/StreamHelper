#include "vcam/frame_ipc.h"
#include <sddl.h>
#include <memory>
#include <mutex>
#include <thread>
#include <chrono>
#include <string>
#include <array>
#include <atomic>

struct Frame {
    FrameHeader header;
    std::vector<uint8_t> pixels;
};
static std::mutex frame_lock;
static std::shared_ptr<Frame> latest;
static std::array<std::shared_ptr<Frame>, 5> pool;
static std::atomic<ULONGLONG> last_reader{0};
static std::atomic<int> last_transport{0};
static std::atomic<bool> compatibility{false};
static ULONGLONG published;
static std::once_flag start_once;

extern "C" void frame_publish(const uint8_t* pixels, uint32_t w, uint32_t h) {
    FrameHeader header{w,h};
    if (!valid_frame(header)) return;
    std::shared_ptr<Frame> f;
    {
        std::lock_guard<std::mutex> lock(frame_lock);
        for (auto& slot : pool) {
            if (!slot) slot = std::make_shared<Frame>();
            if (slot.use_count() == 1) {
                f = slot;
                break;
            }
        }
    }
    if (!f) return;
    f->header = header;
    f->pixels.assign(pixels, pixels + size_t(w)*h*3/2);
    std::lock_guard<std::mutex> lock(frame_lock);
    latest = std::move(f);
    published = GetTickCount64();
}
extern "C" void frame_clear() {
    std::lock_guard<std::mutex> lock(frame_lock);
    latest.reset();
}
extern "C" void frame_compatibility(int enabled) {
    compatibility.store(enabled != 0);
}
static void server(bool legacy) {
    // Only the desktop user and Windows camera services can read the local pipe.
    HANDLE token = nullptr;
    if (!OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &token)) return;
    DWORD n = 0;
    GetTokenInformation(token, TokenUser, nullptr, 0, &n);
    std::vector<uint8_t> data(n);
    if (!n || !GetTokenInformation(token, TokenUser, data.data(), n, &n)) {
        CloseHandle(token);
        return;
    }
    CloseHandle(token);
    LPWSTR sid = nullptr;
    if (!ConvertSidToStringSidW(reinterpret_cast<TOKEN_USER*>(data.data())->User.Sid, &sid)) return;
    BrokerIdentity identity{};
    wcscpy_s(identity.sid, sid);
    std::wstring acl = L"D:P(A;;GA;;;SY)(A;;GA;;;LS)(A;;GA;;;";
    acl += sid;
    acl += L")";
    LocalFree(sid);
    PSECURITY_DESCRIPTOR sd = nullptr;
    if (!ConvertStringSecurityDescriptorToSecurityDescriptorW(acl.c_str(), SDDL_REVISION_1, &sd, nullptr)) return;
    SECURITY_ATTRIBUTES sa{sizeof(sa),sd,FALSE};
    HANDLE pipe = CreateNamedPipeW(legacy ? legacy_pipe : frame_pipe,
        (legacy ? PIPE_ACCESS_OUTBOUND : PIPE_ACCESS_DUPLEX) | FILE_FLAG_OVERLAPPED,
        PIPE_TYPE_BYTE | PIPE_READMODE_BYTE | PIPE_REJECT_REMOTE_CLIENTS,
        4, legacy ? max_frame + sizeof(FrameHeader) : 65536, legacy ? 0 : 4096, 0, &sa);
    LocalFree(sd);
    if (pipe == INVALID_HANDLE_VALUE) return;
    for (;;) {
        OVERLAPPED ov{};
        ov.hEvent = CreateEventW(nullptr, TRUE, FALSE, nullptr);
        if (!ov.hEvent) break;
        BOOL connected = ConnectNamedPipe(pipe, &ov);
        if (!connected) {
            auto error = GetLastError();
            if (error == ERROR_PIPE_CONNECTED) connected = TRUE;
            else if (error == ERROR_IO_PENDING) {
                DWORD transferred;
                connected = GetOverlappedResult(pipe, &ov, &transferred, TRUE);
            }
        }
        CloseHandle(ov.hEvent);
        if (connected && legacy) {
            std::shared_ptr<Frame> f;
            {
                std::lock_guard<std::mutex> lock(frame_lock);
                if (GetTickCount64() - published < 2500) f = latest;
            }
            FrameHeader header = f ? f->header : FrameHeader{};
            last_transport.store(2);
            last_reader.store(GetTickCount64());
            if (pipe_io(pipe, &header, sizeof(header), true) && f)
                pipe_io(pipe, f->pixels.data(), DWORD(f->pixels.size()), true);
            FlushFileBuffers(pipe);
        } else if (connected) {
            FrameRequest request{};
            BrokerIdentity hello = compatibility.load() ? BrokerIdentity{} : identity;
            if (pipe_io(pipe, &hello, sizeof(hello), true) &&
                pipe_io(pipe, &request, sizeof(request), false)) {
                std::shared_ptr<Frame> f;
                {
                    std::lock_guard<std::mutex> lock(frame_lock);
                    if (GetTickCount64() - published < 2500) f = latest;
                }
                request.mapping[_countof(request.mapping)-1] = 0;
                FrameResponse response{f ? f->header : FrameHeader{}, 0};
                if (f && !compatibility.load() && valid_mapping(request.mapping)) {
                    HANDLE mapping = OpenFileMappingW(FILE_MAP_WRITE, FALSE, request.mapping);
                    if (mapping) {
                        void* view = MapViewOfFile(mapping, FILE_MAP_WRITE, 0, 0, max_frame);
                        if (view) {
                            memcpy(view, f->pixels.data(), f->pixels.size());
                            UnmapViewOfFile(view);
                            response.shared = 1;
                        }
                        CloseHandle(mapping);
                    }
                }
                last_transport.store(response.shared ? 1 : 2);
                last_reader.store(GetTickCount64());
                if (pipe_io(pipe, &response, sizeof(response), true) && f && !response.shared)
                    pipe_io(pipe, f->pixels.data(), DWORD(f->pixels.size()), true);
                FlushFileBuffers(pipe);
            }
        }
        DisconnectNamedPipe(pipe);
    }
    CloseHandle(pipe);
}
extern "C" int frame_transport() {
    return GetTickCount64() - last_reader.load() < 1500 ? last_transport.load() : 0;
}
extern "C" void frame_start() {
    std::call_once(start_once, [] {
        for (int i = 0; i < 3; ++i) {
            std::thread(server, false).detach();
            std::thread(server, true).detach();
        }
    });
}

extern "C" int frame_test() {
    // Portrait source kept intact in a landscape stream, with neutral black margins.
    uint8_t src[] = {64,64,64,64,64,64,64,64,90,90,200,200};
    uint8_t out[8*4*3/2]{};
    make_nv12(out, 8, 4, 8, {2,4}, src);
    if (out[0] != 16 || out[2] != 64 || out[4] != 16 ||
        out[32] != 128 || out[34] != 90 || out[35] != 200) return 1;
    make_nv12(out, 8, 4, 8, {}, nullptr);
    if (out[2] != 16 || out[35] != 128) return 2;
    uint8_t direct[12]{};
    make_nv12(direct, 2, 4, 2, {2,4}, src);
    if (direct[0] != 64 || direct[8] != 90 || direct[9] != 200 ||
        direct[10] != 90 || direct[11] != 200) return 5;
    frame_start();
    frame_publish(src, 2, 4);
    FrameHeader h{};
    FrameReader reader;
    const uint8_t* pixels = nullptr;
    for (int i = 0; i < 30 && !pixels; ++i) {
        Sleep(10);
        pixels = reader.read(h, true, false);
    }
    if (!pixels || !reader.used_shared_memory() || h.width != 2 || h.height != 4 ||
        memcmp(pixels, src, sizeof(src))) return 3;
    // The compatibility path must still work if shared memory is unavailable.
    pixels = reader.read(h, false);
    if (!pixels || reader.used_shared_memory() || memcmp(pixels, src, sizeof(src))) return 4;
    frame_compatibility(1);
    pixels = reader.read(h, true, false);
    frame_compatibility(0);
    if (!pixels || reader.used_shared_memory() || memcmp(pixels, src, sizeof(src))) return 6;
    frame_clear();
    return 0;
}

#include <mfapi.h>
#include <mfidl.h>
#include <wrl/client.h>
using Microsoft::WRL::ComPtr;

#define SOURCE_CHECK(expr) do { HRESULT hr = (expr); if (FAILED(hr)) return hr; } while (0)
static HRESULT check_source() {
    HMODULE module = LoadLibraryW(L"vcam-output\\VCamSampleSource.dll");
    if (!module) return HRESULT_FROM_WIN32(GetLastError());
    // Keep the DLL loaded until process exit; Media Foundation may retain COM objects.
    using Factory = HRESULT (STDAPICALLTYPE*)(REFCLSID, REFIID, void**);
    auto factory = reinterpret_cast<Factory>(GetProcAddress(module, "DllGetClassObject"));
    if (!factory) return E_FAIL;
    const CLSID clsid = {0xe72c2e59,0x1389,0x44f4,{0x8e,0x4d,0x27,0x94,0x8a,0x91,0x7f,0x36}};
    ComPtr<IClassFactory> cf;
    SOURCE_CHECK(factory(clsid, IID_PPV_ARGS(&cf)));
    ComPtr<IMFActivate> activate;
    SOURCE_CHECK(cf->CreateInstance(nullptr, IID_PPV_ARGS(&activate)));
    ComPtr<IMFMediaSource> source;
    SOURCE_CHECK(activate->ActivateObject(IID_PPV_ARGS(&source)));
    ComPtr<IMFPresentationDescriptor> pd;
    SOURCE_CHECK(source->CreatePresentationDescriptor(&pd));
    ComPtr<IMFStreamDescriptor> sd;
    BOOL selected = FALSE;
    SOURCE_CHECK(pd->GetStreamDescriptorByIndex(0, &selected, &sd));
    ComPtr<IMFMediaTypeHandler> handler;
    SOURCE_CHECK(sd->GetMediaTypeHandler(&handler));
    DWORD count = 0;
    SOURCE_CHECK(handler->GetMediaTypeCount(&count));
    if (count != 18) return E_FAIL;
    // Default output remains 1920x1080/30 regardless of the input dimensions.
    SOURCE_CHECK(pd->SelectStream(0));
    PROPVARIANT start{};
    SOURCE_CHECK(source->Start(pd.Get(), nullptr, &start));
    ComPtr<IMFMediaEvent> evt;
    SOURCE_CHECK(source->GetEvent(MF_EVENT_FLAG_NO_WAIT, &evt));
    MediaEventType eventType;
    SOURCE_CHECK(evt->GetType(&eventType));
    if (eventType != MENewStream) return E_FAIL;
    PROPVARIANT value{};
    SOURCE_CHECK(evt->GetValue(&value));
    ComPtr<IMFMediaStream> stream;
    HRESULT hr = value.punkVal->QueryInterface(IID_PPV_ARGS(&stream));
    PropVariantClear(&value);
    SOURCE_CHECK(hr);
    evt.Reset();
    SOURCE_CHECK(stream->GetEvent(MF_EVENT_FLAG_NO_WAIT, &evt));
    int index = 0;
    for (const FrameHeader h : {FrameHeader{640,480},FrameHeader{480,640},FrameHeader{1920,1080},
        FrameHeader{640,480},FrameHeader{480,640},FrameHeader{1920,1080}}) {
        std::vector<uint8_t> input(h.width*h.height*3/2, 128);
        memset(input.data(), 80, h.width*h.height);
        frame_publish(input.data(), h.width, h.height);
        SOURCE_CHECK(stream->RequestSample(nullptr));
        evt.Reset();
        SOURCE_CHECK(stream->GetEvent(MF_EVENT_FLAG_NO_WAIT, &evt));
        SOURCE_CHECK(evt->GetType(&eventType));
        if (eventType != MEMediaSample) return E_FAIL;
        PROPVARIANT sampleValue{};
        SOURCE_CHECK(evt->GetValue(&sampleValue));
        ComPtr<IMFSample> sample;
        HRESULT sampleHr = sampleValue.punkVal->QueryInterface(IID_PPV_ARGS(&sample));
        PropVariantClear(&sampleValue);
        SOURCE_CHECK(sampleHr);
        ComPtr<IMFMediaBuffer> buffer;
        SOURCE_CHECK(sample->GetBufferByIndex(0, &buffer));
        DWORD len = 0;
        SOURCE_CHECK(buffer->GetCurrentLength(&len));
        if (len != 1920*1080*3/2) return E_FAIL;
        BYTE* data = nullptr;
        SOURCE_CHECK(buffer->Lock(&data, nullptr, nullptr));
        auto center = data[540*1920+960];
        SOURCE_CHECK(buffer->Unlock());
        if (center != 80 || frame_transport() != (++index <= 5 ? 2 : 1)) return E_FAIL;
    }
    frame_clear();
    SOURCE_CHECK(source->Stop());
    SOURCE_CHECK(source->Shutdown());
    return S_OK;
}
extern "C" int frame_source_test() {
    HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    if (FAILED(hr)) return hr;
    hr = MFStartup(MF_VERSION);
    if (SUCCEEDED(hr)) {
        hr = check_source();
        MFShutdown();
    }
    CoUninitialize();
    return hr;
}
