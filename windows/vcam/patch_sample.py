from pathlib import Path
import shutil

root = Path(__file__).resolve().parent
sample = root.parent.parent / "vcam-sample" / "VCamSampleSource"

def replace(path, old, new):
    p = sample / path
    s = p.read_text(encoding="utf-8-sig")
    assert old in s, (path, old)
    p.write_text(s.replace(old, new), encoding="utf-8")

def method(path, start, end, body):
    p = sample / path
    s = p.read_text(encoding="utf-8-sig")
    a = s.index(start)
    b = s.index(end, a)
    p.write_text(s[:a] + body + "\n\n" + s[b:], encoding="utf-8")

shutil.copyfile(root / "frame_ipc.h", sample / "frame_ipc.h")
replace("MediaStream.cpp", '#include "MediaSource.h"', '#include "MediaSource.h"\n#include "frame_ipc.h"')
replace("MediaStream.h", "FrameGenerator _generator;", """UINT32 _width = 1920, _height = 1080;
    LONGLONG _duration = 333333, _next = 0;
    FrameReader _reader;
    std::vector<uint8_t> _conversionScratch;""")
replace("MediaStream.h", "#pragma once", "#pragma once\n#include <vector>\n#include \"frame_ipc.h\"")
method("MediaStream.cpp", "HRESULT MediaStream::Initialize", "HRESULT MediaStream::Start", r'''HRESULT MediaStream::Initialize(IMFMediaSource* source, int index)
{
    RETURN_HR_IF_NULL(E_POINTER, source);
    _source = source;
    _index = index;
    RETURN_IF_FAILED(SetGUID(MF_DEVICESTREAM_STREAM_CATEGORY, PINNAME_VIDEO_CAPTURE));
    RETURN_IF_FAILED(SetUINT32(MF_DEVICESTREAM_STREAM_ID, index));
    RETURN_IF_FAILED(SetUINT32(MF_DEVICESTREAM_FRAMESERVER_SHARED, 1));
    RETURN_IF_FAILED(SetUINT32(MF_DEVICESTREAM_ATTRIBUTE_FRAMESOURCE_TYPES, MFFrameSourceTypes::MFFrameSourceTypes_Color));
    RETURN_IF_FAILED(MFCreateEventQueue(&_queue));
    const UINT32 sizes[][2] = {{1920,1080},{1280,720},{640,480},{1080,1920},{720,1280},{480,640}};
    std::vector<wil::com_ptr_nothrow<IMFMediaType>> types;
    std::vector<IMFMediaType*> raw;
    for (const GUID& format : {MFVideoFormat_NV12, MFVideoFormat_YUY2, MFVideoFormat_RGB32}) {
        const bool rgb = format == MFVideoFormat_RGB32;
        const bool yuy2 = format == MFVideoFormat_YUY2;
        const UINT32 bits = rgb ? 32 : (yuy2 ? 16 : 12);
        for (const auto& size : sizes) {
            for (UINT32 fps : {30u,60u,15u}) {
                wil::com_ptr_nothrow<IMFMediaType> type;
                RETURN_IF_FAILED(MFCreateMediaType(&type));
                RETURN_IF_FAILED(type->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video));
                RETURN_IF_FAILED(type->SetGUID(MF_MT_SUBTYPE, format));
                RETURN_IF_FAILED(type->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive));
                RETURN_IF_FAILED(type->SetUINT32(MF_MT_ALL_SAMPLES_INDEPENDENT, TRUE));
                RETURN_IF_FAILED(type->SetUINT32(MF_MT_FIXED_SIZE_SAMPLES, TRUE));
                RETURN_IF_FAILED(type->SetUINT32(MF_MT_DEFAULT_STRIDE, size[0]*(rgb ? 4 : (yuy2 ? 2 : 1))));
                RETURN_IF_FAILED(type->SetUINT32(MF_MT_SAMPLE_SIZE, size[0]*size[1]*bits/8));
                RETURN_IF_FAILED(type->SetUINT32(MF_MT_AVG_BITRATE, size[0]*size[1]*bits*fps));
                if (!rgb) {
                    RETURN_IF_FAILED(type->SetUINT32(MF_MT_YUV_MATRIX, MFVideoTransferMatrix_BT709));
                }
                RETURN_IF_FAILED(type->SetUINT32(MF_MT_VIDEO_NOMINAL_RANGE, rgb ? MFNominalRange_0_255 : MFNominalRange_16_235));
                RETURN_IF_FAILED(MFSetAttributeSize(type.get(), MF_MT_FRAME_SIZE, size[0], size[1]));
                RETURN_IF_FAILED(MFSetAttributeRatio(type.get(), MF_MT_FRAME_RATE, fps, 1));
                RETURN_IF_FAILED(MFSetAttributeRatio(type.get(), MF_MT_PIXEL_ASPECT_RATIO, 1, 1));
                raw.push_back(type.get());
                types.push_back(std::move(type));
            }
        }
    }
    RETURN_IF_FAILED(MFCreateStreamDescriptor(_index, DWORD(raw.size()), raw.data(), &_descriptor));
    wil::com_ptr_nothrow<IMFMediaTypeHandler> handler;
    RETURN_IF_FAILED(_descriptor->GetMediaTypeHandler(&handler));
    RETURN_IF_FAILED(handler->SetCurrentMediaType(raw[0]));
    return S_OK;
}''')
method("MediaStream.cpp", "HRESULT MediaStream::Start", "HRESULT MediaStream::Stop", r'''HRESULT MediaStream::Start(IMFMediaType* type)
{
    RETURN_HR_IF(MF_E_SHUTDOWN, !_queue);
    if (type) {
        RETURN_IF_FAILED(type->GetGUID(MF_MT_SUBTYPE, &_format));
        RETURN_HR_IF(MF_E_INVALIDMEDIATYPE, _format != MFVideoFormat_NV12 && _format != MFVideoFormat_YUY2 && _format != MFVideoFormat_RGB32);
        RETURN_IF_FAILED(MFGetAttributeSize(type, MF_MT_FRAME_SIZE, &_width, &_height));
        RETURN_HR_IF(MF_E_INVALIDMEDIATYPE, !valid_frame({_width,_height}));
        UINT32 num=0, den=0;
        RETURN_IF_FAILED(MFGetAttributeRatio(type, MF_MT_FRAME_RATE, &num, &den));
        RETURN_HR_IF(MF_E_INVALIDMEDIATYPE, !num || !den || num > 60*uint64_t(den) || num < 15*uint64_t(den));
        _duration = 10000000LL*den/num;
    }
    _next = 0;
    _reader.restart();
    RETURN_IF_FAILED(_queue->QueueEventParamVar(MEStreamStarted, GUID_NULL, S_OK, nullptr));
    _state = MF_STREAM_STATE_RUNNING;
    return S_OK;
}''')
replace("MediaStream.cpp", "RETURN_HR_IF(MF_E_SHUTDOWN, !_queue || !_allocator);\n\n\tRETURN_IF_FAILED(_allocator->UninitializeSampleAllocator());", "RETURN_HR_IF(MF_E_SHUTDOWN, !_queue);")
replace("MediaStream.cpp", "MFSampleAllocatorUsage_UsesProvidedAllocator", "MFSampleAllocatorUsage_UsesCustomAllocator")
method("MediaStream.cpp", "HRESULT MediaStream::SetD3DManager", "void MediaStream::Shutdown", r'''HRESULT MediaStream::SetD3DManager(IUnknown*)
{
    return S_OK;
}''')
method("MediaStream.cpp", "STDMETHODIMP MediaStream::RequestSample", "// IMFMediaStream2", r'''STDMETHODIMP MediaStream::RequestSample(IUnknown* pToken)
{
    winrt::slim_lock_guard lock(_lock);
    RETURN_HR_IF(MF_E_SHUTDOWN, !_queue);
    RETURN_HR_IF(MF_E_INVALIDREQUEST, _state != MF_STREAM_STATE_RUNNING);

    auto now = MFGetSystemTime();
    if (_next > now) {
        HANDLE timer = CreateWaitableTimerExW(nullptr, nullptr, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_ALL_ACCESS);
        if (timer) {
            LARGE_INTEGER due{};
            due.QuadPart = -(_next-now);
            if (SetWaitableTimer(timer, &due, 0, nullptr, nullptr, FALSE))
                WaitForSingleObject(timer, 100);
            CloseHandle(timer);
        } else Sleep(DWORD((_next-now+9999)/10000));
    }
    now = MFGetSystemTime();
    _next = (_next > 0 && now-_next < _duration) ? _next+_duration : now+_duration;
    wil::com_ptr_nothrow<IMFSample> sample;
    wil::com_ptr_nothrow<IMFMediaBuffer> buffer;
    RETURN_IF_FAILED(MFCreateSample(&sample));
    const bool yuy2 = _format == MFVideoFormat_YUY2;
    const bool rgb = _format == MFVideoFormat_RGB32;
    DWORD size = _width*_height*(rgb ? 8 : (yuy2 ? 4 : 3))/2;
    RETURN_IF_FAILED(MFCreateMemoryBuffer(size, &buffer));
    BYTE* out = nullptr;
    RETURN_IF_FAILED(buffer->Lock(&out, nullptr, nullptr));
    FrameHeader h{};
    const uint8_t* pixels = _reader.read(h);
    if (rgb) {
        make_xrgb(out, _width, _height, h, pixels, _conversionScratch);
    } else if (yuy2) {
        make_yuy2(out, _width, _height, h, pixels, _conversionScratch);
    } else {
        make_nv12(out, _width, _height, _width, h, pixels);
    }
    RETURN_IF_FAILED(buffer->Unlock());
    RETURN_IF_FAILED(buffer->SetCurrentLength(size));
    RETURN_IF_FAILED(sample->AddBuffer(buffer.get()));
    RETURN_IF_FAILED(sample->SetSampleTime(now));
    RETURN_IF_FAILED(sample->SetSampleDuration(_duration));
    RETURN_IF_FAILED(sample->SetUINT32(MFSampleExtension_CleanPoint, TRUE));
    if (pToken) RETURN_IF_FAILED(sample->SetUnknown(MFSampleExtension_Token, pToken));
    RETURN_IF_FAILED(_queue->QueueEventParamUnk(MEMediaSample, GUID_NULL, S_OK, sample.get()));
    return S_OK;
}''')
replace("MediaStream.cpp", "if (_state = value)", "if (_state == value)")
replace("Activator.cpp", "RETURN_IF_FAILED(SetUINT32(MF_VIRTUALCAMERA_PROVIDE_ASSOCIATED_CAMERA_SOURCES, 1));", "")
replace("dllmain.cpp", "{ 0x3cad447d,0xf283,0x4af4,{0xa3,0xb2,0x6f,0x53,0x63,0x30,0x9f,0x52} }", "{ 0xe72c2e59,0x1389,0x44f4,{0x8e,0x4d,0x27,0x94,0x8a,0x91,0x7f,0x36} }")
replace("dllmain.cpp", "using registry_key = winrt::handle_type<registry_traits>;", r'''using registry_key = winrt::handle_type<registry_traits>;

static HRESULT RegisterCamera(bool install)
{
    HRESULT result = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    bool com = SUCCEEDED(result);
    if (FAILED(result) && result != RPC_E_CHANGED_MODE) return result;
    result = MFStartup(MF_VERSION);
    if (SUCCEEDED(result)) {
        wil::com_ptr_nothrow<IMFVirtualCamera> camera;
        auto library = LoadLibraryW(L"mfsensorgroup.dll");
        auto createCamera = library ? reinterpret_cast<decltype(&MFCreateVirtualCamera)>(GetProcAddress(library, "MFCreateVirtualCamera")) : nullptr;
        result = createCamera ? createCamera(MFVirtualCameraType_SoftwareCameraSource,
            MFVirtualCameraLifetime_System, MFVirtualCameraAccess_AllUsers,
            L"StreamHelper", L"{E72C2E59-1389-44F4-8E4D-27948A917F36}", nullptr, 0, &camera) : HRESULT_FROM_WIN32(ERROR_NOT_SUPPORTED);
        if (SUCCEEDED(result)) result = install ? camera->Start(nullptr) : camera->Remove();
        camera.reset();
        if (library) FreeLibrary(library);
        MFShutdown();
    }
    if (com) CoUninitialize();
    return result;
}''')
replace("dllmain.cpp", 'RETURN_IF_WIN32_ERROR(RegWriteValue(key.get(), L"ThreadingModel", L"Both"));\n\treturn S_OK;', 'RETURN_IF_WIN32_ERROR(RegWriteValue(key.get(), L"ThreadingModel", L"Both"));\n\treturn RegisterCamera(true);')
replace("dllmain.cpp", "RETURN_IF_WIN32_ERROR(RegDeleteTree(HKEY_LOCAL_MACHINE, path.c_str()));", "RegisterCamera(false);\n\tRETURN_IF_WIN32_ERROR(RegDeleteTree(HKEY_LOCAL_MACHINE, path.c_str()));")
