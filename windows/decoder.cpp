#define NOMINMAX
#include <windows.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mftransform.h>
#include <mferror.h>
#include <wmcodecdsp.h>
#include <wrl/client.h>
#include <new>
#include <algorithm>

using Microsoft::WRL::ComPtr;
#define CHECK(call) do { HRESULT hr_ = (call); if (FAILED(hr_)) return hr_; } while (0)

struct Decoder {
    bool com = false, mf = false;
    ComPtr<IMFTransform> transform;
    ComPtr<IMFSample> output;
    ComPtr<IMFMediaBuffer> buffer;
    UINT32 width, height, pitch, rows;
    LONGLONG time = 0, duration;

    ~Decoder() {
        output.Reset();
        buffer.Reset();
        transform.Reset();
        if (mf) MFShutdown();
        if (com) CoUninitialize();
    }

    HRESULT setOutput() {
        output.Reset();
        buffer.Reset();
        for (DWORD index = 0; ; index++) {
            ComPtr<IMFMediaType> type;
            CHECK(transform->GetOutputAvailableType(0, index, &type));
            GUID format;
            CHECK(type->GetGUID(MF_MT_SUBTYPE, &format));
            if (format != MFVideoFormat_IYUV && format != MFVideoFormat_I420) continue;
            UINT32 columns;
            CHECK(MFGetAttributeSize(type.Get(), MF_MT_FRAME_SIZE, &columns, &rows));
            if (columns < width || columns > width + 64 || rows < height || rows > height + 64) return MF_E_INVALIDMEDIATYPE;
            pitch = MFGetAttributeUINT32(type.Get(), MF_MT_DEFAULT_STRIDE, columns);
            if (pitch < width || pitch > 4096 || (pitch & 1) || (rows & 1)) return MF_E_INVALIDMEDIATYPE;
            CHECK(transform->SetOutputType(0, type.Get(), 0));
            MFT_OUTPUT_STREAM_INFO info{};
            CHECK(transform->GetOutputStreamInfo(0, &info));
            CHECK(MFCreateSample(&output));
            CHECK(MFCreateAlignedMemoryBuffer(std::max<DWORD>(info.cbSize, pitch * rows * 3 / 2), MF_16_BYTE_ALIGNMENT, &buffer));
            return output->AddBuffer(buffer.Get());
        }
    }

    HRESULT start(UINT32 w, UINT32 h, UINT32 fps) {
        width = w;
        height = h;
        duration = 10000000 / fps;
        CHECK(CoInitializeEx(nullptr, COINIT_MULTITHREADED));
        com = true;
        CHECK(MFStartup(MF_VERSION));
        mf = true;
        CHECK(CoCreateInstance(CLSID_CMSH264DecoderMFT, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&transform)));
        ComPtr<IMFAttributes> attrs;
        CHECK(transform->GetAttributes(&attrs));
        CHECK(attrs->SetUINT32(MF_LOW_LATENCY, TRUE));
        ComPtr<IMFMediaType> input;
        CHECK(MFCreateMediaType(&input));
        CHECK(input->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video));
        CHECK(input->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_H264));
        CHECK(input->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive));
        CHECK(MFSetAttributeSize(input.Get(), MF_MT_FRAME_SIZE, w, h));
        CHECK(MFSetAttributeRatio(input.Get(), MF_MT_FRAME_RATE, fps, 1));
        CHECK(transform->SetInputType(0, input.Get(), 0));
        CHECK(setOutput());
        CHECK(transform->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0));
        return transform->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
    }

    HRESULT decode(const BYTE* data, DWORD size, BYTE* planes) {
        ComPtr<IMFSample> sample;
        ComPtr<IMFMediaBuffer> bytes;
        CHECK(MFCreateSample(&sample));
        CHECK(MFCreateMemoryBuffer(size, &bytes));
        BYTE* ptr;
        CHECK(bytes->Lock(&ptr, nullptr, nullptr));
        memcpy(ptr, data, size);
        CHECK(bytes->Unlock());
        CHECK(bytes->SetCurrentLength(size));
        CHECK(sample->AddBuffer(bytes.Get()));
        CHECK(sample->SetSampleTime(time));
        CHECK(sample->SetSampleDuration(duration));
        time += duration;
        CHECK(transform->ProcessInput(0, sample.Get(), 0));
        bool ready = false;
        for (int tries = 0; tries < 16; ++tries) {
            MFT_OUTPUT_DATA_BUFFER result{};
            result.pSample = output.Get();
            DWORD flags = 0;
            CHECK(buffer->SetCurrentLength(0));
            HRESULT hr = transform->ProcessOutput(0, 1, &result, &flags);
            if (result.pEvents) result.pEvents->Release();
            if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) return ready ? S_OK : S_FALSE;
            if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
                CHECK(setOutput());
                continue;
            }
            CHECK(hr);
            DWORD len;
            CHECK(buffer->GetCurrentLength(&len));
            if (len < pitch * rows * 3 / 2) return MF_E_BUFFERTOOSMALL;
            CHECK(buffer->Lock(&ptr, nullptr, nullptr));
            BYTE* dst = planes;
            for (int i = 0; i < 3; ++i) {
                const UINT32 div = i ? 2 : 1;
                for (UINT32 y = 0; y < height / div; ++y) {
                    memcpy(dst, ptr + y * (pitch / div), width / div);
                    dst += width / div;
                }
                ptr += (pitch / div) * (rows / div);
            }
            CHECK(buffer->Unlock());
            ready = true;
        }
        return E_UNEXPECTED;
    }
};

extern "C" HRESULT decoder_open(Decoder** out, UINT32 w, UINT32 h, UINT32 rate) {
    Decoder* decoder = new (std::nothrow) Decoder();
    if (!decoder) return E_OUTOFMEMORY;
    HRESULT hr = decoder->start(w, h, rate);
    if (FAILED(hr)) delete decoder;
    else *out = decoder;
    return hr;
}
extern "C" HRESULT decoder_frame(Decoder* d, const BYTE* data, DWORD size, BYTE* planes) {
    return d->decode(data, size, planes);
}
extern "C" void decoder_close(Decoder* d) { delete d; }
