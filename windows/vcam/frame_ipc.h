#pragma once
#include <windows.h>
#include <cstdint>
#include <vector>
#include <algorithm>
#include <cstring>
#include <sddl.h>
#include <objbase.h>
#include <string>
#include <cwchar>
#if defined(_M_X64)
#include <emmintrin.h>
#endif
#pragma comment(lib, "advapi32.lib")
#pragma comment(lib, "ole32.lib")

inline constexpr wchar_t frame_pipe[] = L"\\\\.\\pipe\\StreamHelper.Frame.v2";
inline constexpr wchar_t legacy_pipe[] = L"\\\\.\\pipe\\StreamHelper.Frame.v1";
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
struct BrokerIdentity { wchar_t sid[184]; };
struct FrameRequest { wchar_t mapping[128]; };
struct FrameResponse { FrameHeader header; uint32_t shared; };

inline bool valid_mapping(const wchar_t* name) {
    constexpr wchar_t global[] = L"Global\\StreamHelper.Frame.";
    constexpr wchar_t local[] = L"Local\\StreamHelper.Frame.";
    const wchar_t* guid = nullptr;
    if (!wcsncmp(name, global, _countof(global)-1)) guid = name + _countof(global)-1;
    if (!wcsncmp(name, local, _countof(local)-1)) guid = name + _countof(local)-1;
    if (!guid || wcslen(guid) != 38 || guid[0] != L'{' || guid[37] != L'}') return false;
    GUID parsed{};
    return SUCCEEDED(CLSIDFromString(guid, &parsed));
}

// A camera running as a Windows service creates the global paging-file section.
// The desktop opens it with its own user SID. No on-disk video file is created.
class FrameReader {
    HANDLE section = nullptr;
    uint8_t* view = nullptr;
    std::wstring identity;
    FrameRequest request{};
    std::vector<uint8_t> fallback;
    bool shared = false;
    unsigned startup_frames = 0;
    ULONGLONG retry_shared_at = 0;

    void reset() {
        if (view) UnmapViewOfFile(view);
        if (section) CloseHandle(section);
        view = nullptr;
        section = nullptr;
        request = {};
    }

    void prepare(const wchar_t* sid) {
        if (identity == sid) return;
        reset();
        identity = sid;
        PSID parsed = nullptr;
        if (!ConvertStringSidToSidW(sid, &parsed)) return;
        LPWSTR canonical = nullptr;
        BOOL converted = ConvertSidToStringSidW(parsed, &canonical);
        LocalFree(parsed);
        if (!converted) return;
        std::wstring acl = L"D:P(A;;GA;;;SY)(A;;GA;;;LS)(A;;GA;;;OW)(A;;GRGW;;;";
        acl += canonical;
        acl += L")S:(ML;;NW;;;ME)";
        LocalFree(canonical);
        PSECURITY_DESCRIPTOR sd = nullptr;
        if (!ConvertStringSecurityDescriptorToSecurityDescriptorW(acl.c_str(), SDDL_REVISION_1, &sd, nullptr)) return;
        SECURITY_ATTRIBUTES sa{sizeof(sa), sd, FALSE};
        GUID guid{};
        wchar_t suffix[40]{};
        if (SUCCEEDED(CoCreateGuid(&guid)) && StringFromGUID2(guid, suffix, _countof(suffix))) {
            for (const wchar_t* prefix : {L"Global\\StreamHelper.Frame.", L"Local\\StreamHelper.Frame."}) {
                std::wstring name = std::wstring(prefix) + suffix;
                section = CreateFileMappingW(INVALID_HANDLE_VALUE, &sa, PAGE_READWRITE, 0, max_frame, name.c_str());
                if (section && GetLastError() != ERROR_ALREADY_EXISTS) {
                    view = static_cast<uint8_t*>(MapViewOfFile(section, FILE_MAP_READ, 0, 0, max_frame));
                    if (view) {
                        wcscpy_s(request.mapping, name.c_str());
                        break;
                    }
                }
                if (section) CloseHandle(section);
                section = nullptr;
            }
        }
        LocalFree(sd);
    }

    const uint8_t* read_legacy(FrameHeader& h) {
        shared = false;
        h = {};
        HANDLE pipe = CreateFileW(legacy_pipe, GENERIC_READ, 0, nullptr, OPEN_EXISTING,
            FILE_FLAG_OVERLAPPED | SECURITY_SQOS_PRESENT | SECURITY_IDENTIFICATION, nullptr);
        if (pipe == INVALID_HANDLE_VALUE) return nullptr;
        bool ok = pipe_io(pipe, &h, sizeof(h), false) && valid_frame(h);
        if (ok) {
            fallback.resize(size_t(h.width)*h.height*3/2);
            ok = pipe_io(pipe, fallback.data(), DWORD(fallback.size()), false);
        }
        CloseHandle(pipe);
        if (!ok) h = {};
        return ok ? fallback.data() : nullptr;
    }

public:
    FrameReader() = default;
    FrameReader(const FrameReader&) = delete;
    FrameReader& operator=(const FrameReader&) = delete;
    ~FrameReader() { reset(); }
    bool used_shared_memory() const { return shared; }

    void restart() {
        startup_frames = 0;
        retry_shared_at = 0;
    }

    const uint8_t* read(FrameHeader& h, bool allow_shared = true, bool warmup = true) {
        if (warmup && allow_shared && startup_frames < 5) {
            const uint8_t* p = read_legacy(h);
            ++startup_frames;
            if (p) return p;
        }
        if (warmup && GetTickCount64() < retry_shared_at) return read_legacy(h);
        shared = false;
        h = {};
        HANDLE pipe = CreateFileW(frame_pipe, GENERIC_READ | GENERIC_WRITE, 0, nullptr, OPEN_EXISTING,
            FILE_FLAG_OVERLAPPED | SECURITY_SQOS_PRESENT | SECURITY_IDENTIFICATION, nullptr);
        if (pipe == INVALID_HANDLE_VALUE) {
            retry_shared_at = GetTickCount64()+1000;
            return read_legacy(h);
        }
        BrokerIdentity broker{};
        FrameResponse response{};
        const uint8_t* pixels = nullptr;
        bool received = false;
        if (pipe_io(pipe, &broker, sizeof(broker), false)) {
            broker.sid[_countof(broker.sid)-1] = 0;
            if (!broker.sid[0]) {
                CloseHandle(pipe);
                retry_shared_at = GetTickCount64()+1000;
                return read_legacy(h);
            }
            if (allow_shared) prepare(broker.sid);
            FrameRequest outgoing = allow_shared ? request : FrameRequest{};
            if (pipe_io(pipe, &outgoing, sizeof(outgoing), true) &&
                pipe_io(pipe, &response, sizeof(response), false)) {
                received = true;
                h = response.header;
                if (!valid_frame(h)) {
                    CloseHandle(pipe);
                    h = {};
                    return nullptr;
                }
                if (response.shared == 1 && view && allow_shared) {
                    shared = true;
                    pixels = view;
                } else if (response.shared == 0) {
                    fallback.resize(size_t(h.width)*h.height*3/2);
                    if (pipe_io(pipe, fallback.data(), DWORD(fallback.size()), false)) pixels = fallback.data();
                }
            }
        }
        CloseHandle(pipe);
        if (!pixels || !received) {
            retry_shared_at = GetTickCount64()+1000;
            return read_legacy(h);
        }
        return pixels;
    }
};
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
    if (!pixels || !valid_frame(in)) {
        memset(out, 16, size_t(stride)*h);
        memset(out + size_t(stride)*h, 128, size_t(stride)*h/2);
        return;
    }
    if (in.width == w && in.height == h && stride == w) {
        size_t area = size_t(w)*h, chroma = area/4;
        memcpy(out, pixels, area);
        const uint8_t* u = pixels + area;
        const uint8_t* v = u + chroma;
        uint8_t* uv = out + area;
        size_t i = 0;
#if defined(_M_X64)
        for (; i+16 <= chroma; i += 16) {
            auto a = _mm_loadu_si128(reinterpret_cast<const __m128i*>(u+i));
            auto b = _mm_loadu_si128(reinterpret_cast<const __m128i*>(v+i));
            _mm_storeu_si128(reinterpret_cast<__m128i*>(uv+2*i), _mm_unpacklo_epi8(a,b));
            _mm_storeu_si128(reinterpret_cast<__m128i*>(uv+2*i+16), _mm_unpackhi_epi8(a,b));
        }
#endif
        for (; i < chroma; ++i) {
            uv[2*i] = u[i];
            uv[2*i+1] = v[i];
        }
        return;
    }
    unsigned dw = w, dh = h;
    if (uint64_t(in.width)*h > uint64_t(w)*in.height)
        dh = (unsigned(uint64_t(w)*in.height/in.width)) & ~1u;
    else
        dw = (unsigned(uint64_t(h)*in.width/in.height)) & ~1u;
    if (dw != w || dh != h || stride != w) {
        memset(out, 16, size_t(stride)*h);
        memset(out + size_t(stride)*h, 128, size_t(stride)*h/2);
    }
    if (!dw || !dh) return;
    unsigned left = ((w-dw)/2)&~1u, top = ((h-dh)/2)&~1u;
    unsigned area = in.width*in.height;
    scale_plane(pixels, in.width, in.height, out + top*stride+left, dw, dh, stride, 1);
    auto uv = out + size_t(stride)*h + top/2*stride+left;
    scale_plane(pixels+area, in.width/2, in.height/2, uv, dw/2, dh/2, stride, 2);
    scale_plane(pixels+area+area/4, in.width/2, in.height/2, uv+1, dw/2, dh/2, stride, 2);
}

inline void make_yuy2(uint8_t* out, unsigned w, unsigned h, FrameHeader in,
    const uint8_t* pixels, std::vector<uint8_t>& scratch) {
    const size_t area = size_t(w)*h;
    const bool direct = pixels && valid_frame(in) && in.width == w && in.height == h;
    if (!direct) {
        scratch.resize(area*3/2);
        make_nv12(scratch.data(), w, h, w, in, pixels);
        pixels = scratch.data();
    }
    for (unsigned y = 0; y < h; ++y) {
        const auto* luma = pixels + size_t(y)*w;
        const auto* u = pixels + area + size_t(y/2)*(direct ? w/2 : w);
        const auto* v = direct ? u + area/4 : u + 1;
        auto* dst = out + size_t(y)*w*2;
        unsigned x = 0;
#if defined(_M_X64)
        for (; x+16 <= w; x += 16) {
            auto yy = _mm_loadu_si128(reinterpret_cast<const __m128i*>(luma+x));
            auto uv = direct
                ? _mm_unpacklo_epi8(_mm_loadl_epi64(reinterpret_cast<const __m128i*>(u+x/2)),
                                   _mm_loadl_epi64(reinterpret_cast<const __m128i*>(v+x/2)))
                : _mm_loadu_si128(reinterpret_cast<const __m128i*>(u+x));
            _mm_storeu_si128(reinterpret_cast<__m128i*>(dst+2*x), _mm_unpacklo_epi8(yy,uv));
            _mm_storeu_si128(reinterpret_cast<__m128i*>(dst+2*x+16), _mm_unpackhi_epi8(yy,uv));
        }
#endif
        for (; x < w; x += 2) {
            unsigned c = direct ? x/2 : x;
            dst[2*x] = luma[x];
            dst[2*x+1] = u[c];
            dst[2*x+2] = luma[x+1];
            dst[2*x+3] = v[c];
        }
    }
}

inline uint8_t rgb_channel(int value) {
    return uint8_t((std::max)(0, (std::min)(255, (value+128)>>8)));
}

inline void make_xrgb(uint8_t* out, unsigned w, unsigned h, FrameHeader in,
    const uint8_t* pixels, std::vector<uint8_t>& scratch) {
    const size_t area = size_t(w)*h;
    const bool direct = pixels && valid_frame(in) && in.width == w && in.height == h;
    if (!direct) {
        scratch.resize(area*3/2);
        make_nv12(scratch.data(), w, h, w, in, pixels);
        pixels = scratch.data();
    }
    for (unsigned y = 0; y < h; ++y) {
        const auto* luma = pixels + size_t(y)*w;
        const auto* u = pixels + area + size_t(y/2)*(direct ? w/2 : w);
        const auto* v = direct ? u + area/4 : u + 1;
        auto* dst = out + size_t(y)*w*4;
        for (unsigned x = 0; x < w; x += 2) {
            unsigned c = direct ? x/2 : x;
            int cb = int(u[c])-128, cr = int(v[c])-128;
            int blue = 541*cb, green = -55*cb-136*cr, red = 459*cr;
            for (unsigned i = 0; i < 2; ++i) {
                int yy = 298*(int(luma[x+i])-16);
                auto* pixel = dst+4*(x+i);
                pixel[0] = rgb_channel(yy+blue);
                pixel[1] = rgb_channel(yy+green);
                pixel[2] = rgb_channel(yy+red);
                pixel[3] = 255;
            }
        }
    }
}
