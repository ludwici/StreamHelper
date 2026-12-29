#pragma once
#include <windows.h>
#include <cstdint>
#include <vector>
#include <algorithm>
#include <cstring>

inline constexpr wchar_t frame_pipe[] = L"\\\\.\\pipe\\StreamHelper.Frame.v1";
inline constexpr uint32_t max_frame = 1920 * 1080 * 3 / 2;
struct FrameHeader { uint32_t width, height; };
inline bool valid_frame(FrameHeader h) {
    return h.width >= 2 && h.height >= 2 && h.width <= 1920 && h.height <= 1920 &&
        !(h.width % 2) && !(h.height % 2) && uint64_t(h.width) * h.height * 3 / 2 <= max_frame;
}
inline DWORD pipe_chunk(HANDLE pipe, void* data, DWORD length, bool write) {
    OVERLAPPED ov{};
    ov.hEvent = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    if (!ov.hEvent) return false;
    DWORD done = 0;
    bool ok = (write ? WriteFile(pipe, data, length, &done, &ov) :
                       ReadFile(pipe, data, length, &done, &ov)) != FALSE;
    if (!ok && GetLastError() == ERROR_IO_PENDING) {
        if (WaitForSingleObject(ov.hEvent, 100) != WAIT_OBJECT_0) {
            CancelIoEx(pipe, &ov);
            GetOverlappedResult(pipe, &ov, &done, TRUE);
        } else {
            ok = GetOverlappedResult(pipe, &ov, &done, FALSE) != FALSE;
        }
    }
    CloseHandle(ov.hEvent);
    return ok ? done : 0;
}
inline bool pipe_io(HANDLE pipe, void* data, DWORD length, bool write) {
    auto bytes = static_cast<uint8_t*>(data);
    while (length) {
        DWORD n = pipe_chunk(pipe, bytes, length, write);
        if (!n || n > length) return false;
        bytes += n;
        length -= n;
    }
    return true;
}
inline bool receive_frame(FrameHeader& h, std::vector<uint8_t>& pixels) {
    HANDLE pipe = CreateFileW(frame_pipe, GENERIC_READ, 0, nullptr, OPEN_EXISTING,
        FILE_FLAG_OVERLAPPED | SECURITY_SQOS_PRESENT | SECURITY_IDENTIFICATION, nullptr);
    if (pipe == INVALID_HANDLE_VALUE) return false;
    bool ok = pipe_io(pipe, &h, sizeof(h), false) && valid_frame(h);
    if (ok) {
        pixels.resize(h.width * h.height * 3 / 2);
        ok = pipe_io(pipe, pixels.data(), DWORD(pixels.size()), false);
    }
    CloseHandle(pipe);
    return ok;
}
inline void scale_plane(const uint8_t* src, unsigned sw, unsigned sh,
    uint8_t* dst, unsigned dw, unsigned dh, unsigned stride, unsigned step) {
    if (sw == dw && sh == dh) {
        for (unsigned y = 0; y < dh; ++y) {
            if (step == 1) memcpy(dst + y*stride, src+y*sw, sw);
            else for (unsigned x = 0; x < dw; ++x) dst[y*stride+x*step] = src[y*sw+x];
        }
        return;
    }
    // Bilinear resampling using fixed-point interpolation and centered pixel coordinates.
    std::vector<unsigned> horizontal(dw);
    for (unsigned x = 0; x < dw; ++x) {
        int fx = (int)((uint64_t(2*x+1)*sw*128)/dw)-128;
        horizontal[x] = (std::max)(0, (std::min)(fx, int((sw-1)*256)));
    }
    for (unsigned y = 0; y < dh; ++y) {
        int fy = (int)((uint64_t(2*y+1) * sh * 128) / dh) - 128;
        fy = (std::max)(0, (std::min)(fy, int((sh-1)*256)));
        unsigned y0 = fy >> 8, y1 = (std::min)(y0+1, sh-1), wy = fy & 255;
        for (unsigned x = 0; x < dw; ++x) {
            unsigned fx = horizontal[x];
            unsigned x0 = fx >> 8, x1 = (std::min)(x0+1, sw-1), wx = fx & 255;
            unsigned a = src[y0*sw+x0]*(256-wx) + src[y0*sw+x1]*wx;
            unsigned b = src[y1*sw+x0]*(256-wx) + src[y1*sw+x1]*wx;
            dst[y*stride+x*step] = uint8_t((a*(256-wy)+b*wy+32768)>>16);
        }
    }
}
inline void make_nv12(uint8_t* out, unsigned w, unsigned h, unsigned stride,
    FrameHeader in, const uint8_t* pixels) {
    memset(out, 16, size_t(stride)*h);
    memset(out + size_t(stride)*h, 128, size_t(stride)*h/2);
    if (!pixels || !valid_frame(in)) return;
    unsigned dw = w, dh = h;
    if (uint64_t(in.width)*h > uint64_t(w)*in.height)
        dh = (unsigned(uint64_t(w)*in.height/in.width)) & ~1u;
    else
        dw = (unsigned(uint64_t(h)*in.width/in.height)) & ~1u;
    if (!dw || !dh) return;
    unsigned left = ((w-dw)/2)&~1u, top = ((h-dh)/2)&~1u;
    unsigned area = in.width*in.height;
    scale_plane(pixels, in.width, in.height, out + top*stride+left, dw, dh, stride, 1);
    auto uv = out + size_t(stride)*h + top/2*stride+left;
    scale_plane(pixels+area, in.width/2, in.height/2, uv, dw/2, dh/2, stride, 2);
    scale_plane(pixels+area+area/4, in.width/2, in.height/2, uv+1, dw/2, dh/2, stride, 2);
}
