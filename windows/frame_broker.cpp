#include "vcam/frame_ipc.h"
#include <sddl.h>
#include <memory>
#include <mutex>
#include <thread>
#include <chrono>
#include <string>

struct Frame {
    FrameHeader header;
    std::vector<uint8_t> pixels;
};
static std::mutex frame_lock;
static std::shared_ptr<Frame> latest;
static ULONGLONG published;
static std::once_flag start_once;

extern "C" void frame_publish(const uint8_t* pixels, uint32_t w, uint32_t h) {
    FrameHeader header{w,h};
    if (!valid_frame(header)) return;
    auto f = std::make_shared<Frame>();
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
static void server() {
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
    std::wstring acl = L"D:P(A;;GA;;;SY)(A;;GA;;;LS)(A;;GA;;;";
    acl += sid;
    acl += L")";
    LocalFree(sid);
    PSECURITY_DESCRIPTOR sd = nullptr;
    if (!ConvertStringSecurityDescriptorToSecurityDescriptorW(acl.c_str(), SDDL_REVISION_1, &sd, nullptr)) return;
    SECURITY_ATTRIBUTES sa{sizeof(sa),sd,FALSE};
    HANDLE pipe = CreateNamedPipeW(frame_pipe, PIPE_ACCESS_OUTBOUND | FILE_FLAG_OVERLAPPED,
        PIPE_TYPE_BYTE | PIPE_READMODE_BYTE | PIPE_REJECT_REMOTE_CLIENTS,
        4, max_frame + sizeof(FrameHeader), 0, 0, &sa);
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
        if (connected) {
            std::shared_ptr<Frame> f;
            {
                std::lock_guard<std::mutex> lock(frame_lock);
                if (GetTickCount64() - published < 2500) f = latest;
            }
            FrameHeader header = f ? f->header : FrameHeader{};
            if (pipe_io(pipe, &header, sizeof(header), true) && f)
                pipe_io(pipe, f->pixels.data(), DWORD(f->pixels.size()), true);
            // Do not disconnect until the client has received the buffered bytes.
            FlushFileBuffers(pipe);
        }
        DisconnectNamedPipe(pipe);
    }
    CloseHandle(pipe);
}
extern "C" void frame_start() {
    std::call_once(start_once, [] {
        for (int i = 0; i < 3; ++i) std::thread(server).detach();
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
    frame_start();
    frame_publish(src, 2, 4);
    FrameHeader h{};
    std::vector<uint8_t> pixels;
    bool ok = false;
    for (int i = 0; i < 30 && !ok; ++i) {
        Sleep(10);
        ok = receive_frame(h, pixels);
    }
    if (!ok || h.width != 2 || h.height != 4 || pixels.size() != sizeof(src) ||
        memcmp(pixels.data(), src, sizeof(src))) return 3;
    frame_clear();
    return 0;
}
