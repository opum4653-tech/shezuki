// ============================================================================
// GOOGLE SERVICE (STANDALONE ROOT ENGINE)
// Package: com.google.android.helper.services
// Runs as Root (UID 0) to Read/Write Target Game Memory Externally
// ============================================================================
#include <atomic>
#include <chrono>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <sys/prctl.h>
#include <thread>
#include <unistd.h>
#include "state.hpp"
#include "memory.hpp"

static std::atomic<bool> g_serviceRunning{true};

static void signal_handler(int sig) {
    (void)sig;
    g_serviceRunning.store(false, std::memory_order_relaxed);
}

static inline uint64_t steady_ms() {
    return static_cast<uint64_t>(
        std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now().time_since_epoch()).count());
}

#pragma pack(push, 1)
struct StdioConfigPacket {
    uint32_t magic; // 0x4E504D43 ('NPMC')
    uint8_t  espActive;
    uint8_t  needHp;
    uint8_t  needKnocked;
    uint8_t  needName;
    uint8_t  aimEnabled;
    uint8_t  aimSafeMode;
    uint8_t  aimIgnoreKnocked;
    uint8_t  aimIgnoreBots;
    int32_t  aimTrigger;
    int32_t  aimBone;
    int32_t  screenW;
    int32_t  screenH;
    float    aimFov;
    float    aimSmooth;
    float    aimMaxDist;
    int32_t  targetPid;
};
#pragma pack(pop)

static bool write_all_fd(int fd, const void* buf, size_t len) {
    const uint8_t* p = static_cast<const uint8_t*>(buf);
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = write(fd, p + sent, len - sent);
        if (n <= 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

static bool read_all_fd(int fd, void* buf, size_t len) {
    uint8_t* p = static_cast<uint8_t*>(buf);
    size_t got = 0;
    while (got < len) {
        ssize_t n = read(fd, p + got, len - got);
        if (n <= 0) return false;
        got += static_cast<size_t>(n);
    }
    return true;
}

int main(int argc, char** argv) {
    bool stdioMode = (argc > 1 && argv[1] && std::strcmp(argv[1], "--stdio") == 0);
    int stdioPid = (stdioMode && argc > 2 && argv[2]) ? std::atoi(argv[2]) : -1;
    const char* customShm = (!stdioMode && argc > 1 && argv[1] && argv[1][0]) ? argv[1] : nullptr;

    if (!stdioMode) {
        // Detach session & redirect stdio to /dev/null so `su -c` returns immediately
        setsid();
        int devnull = open("/dev/null", O_RDWR);
        if (devnull >= 0) {
            dup2(devnull, STDIN_FILENO);
            dup2(devnull, STDOUT_FILENO);
            dup2(devnull, STDERR_FILENO);
            if (devnull > STDERR_FILENO) close(devnull);
        }
    }

    // Disguise process name as helper.services (15 chars fits TASK_COMM_LEN)
    prctl(PR_SET_NAME, "helper.services", 0, 0, 0);

    signal(SIGTERM, signal_handler);
    signal(SIGINT, signal_handler);
    signal(SIGHUP, signal_handler);
    signal(SIGPIPE, SIG_IGN);

    SharedHub* hub = get_hub(customShm);
    if (!hub) {
        return 1;
    }

    hub->servicePid.store(static_cast<int>(getpid()), std::memory_order_release);
    hub->lastHeartbeat.store(steady_ms(), std::memory_order_release);
    hub->serviceAlive.store(true, std::memory_order_release);
    if (stdioMode && stdioPid > 0) {
        engine_set_target(stdioPid, 0);
    }

    engine_start();

    if (stdioMode) {
        std::thread cfgThread([hub]() {
            StdioConfigPacket pkt{};
            while (g_serviceRunning.load(std::memory_order_relaxed)) {
                if (!read_all_fd(STDIN_FILENO, &pkt, sizeof(pkt))) {
                    g_serviceRunning.store(false, std::memory_order_relaxed);
                    break;
                }
                if (pkt.magic != 0x4E504D43U) continue;
                hub->cfg.espActive.store(pkt.espActive != 0, std::memory_order_relaxed);
                hub->cfg.needHp.store(pkt.needHp != 0, std::memory_order_relaxed);
                hub->cfg.needKnocked.store(pkt.needKnocked != 0, std::memory_order_relaxed);
                hub->cfg.needName.store(pkt.needName != 0, std::memory_order_relaxed);
                hub->cfg.aimEnabled.store(pkt.aimEnabled != 0, std::memory_order_relaxed);
                hub->cfg.aimSafeMode.store(pkt.aimSafeMode != 0, std::memory_order_relaxed);
                hub->cfg.aimIgnoreKnocked.store(pkt.aimIgnoreKnocked != 0, std::memory_order_relaxed);
                hub->cfg.aimIgnoreBots.store(pkt.aimIgnoreBots != 0, std::memory_order_relaxed);
                hub->cfg.aimTrigger.store(pkt.aimTrigger, std::memory_order_relaxed);
                hub->cfg.aimBone.store(pkt.aimBone, std::memory_order_relaxed);
                hub->cfg.screenW.store(pkt.screenW, std::memory_order_relaxed);
                hub->cfg.screenH.store(pkt.screenH, std::memory_order_relaxed);
                hub->cfg.aimFov.store(pkt.aimFov, std::memory_order_relaxed);
                hub->cfg.aimSmooth.store(pkt.aimSmooth, std::memory_order_relaxed);
                hub->cfg.aimMaxDist.store(pkt.aimMaxDist, std::memory_order_relaxed);
                if (pkt.targetPid > 0) {
                    hub->targetPid.store(pkt.targetPid, std::memory_order_relaxed);
                }
            }
        });

        uint32_t lastSeq = 0;
        while (g_serviceRunning.load(std::memory_order_relaxed)) {
            int slot = hub->activeSlot.load(std::memory_order_acquire);
            if (slot >= 0 && slot < kNumSlots) {
                const SharedFrame& f = hub->slots[slot];
                if (f.seq != lastSeq) {
                    lastSeq = f.seq;
                    uint16_t cnt = f.enemyCount;
                    if (cnt > kMaxEnemies) cnt = kMaxEnemies;
                    uint32_t frameLen = static_cast<uint32_t>(offsetof(SharedFrame, enemies) + static_cast<size_t>(cnt) * sizeof(EnemyEntry));
                    uint32_t hdr[2] = { 0x4E504D46U, frameLen };
                    if (!write_all_fd(STDOUT_FILENO, hdr, sizeof(hdr)) || !write_all_fd(STDOUT_FILENO, &f, frameLen)) {
                        g_serviceRunning.store(false, std::memory_order_relaxed);
                        break;
                    }
                }
            }
            usleep(12000);
        }
        if (cfgThread.joinable()) cfgThread.detach();
    } else {
        while (g_serviceRunning.load(std::memory_order_relaxed)) {
            hub->lastHeartbeat.store(steady_ms(), std::memory_order_release);
            hub->serviceAlive.store(true, std::memory_order_release);
            usleep(400000); // 400ms heartbeat
        }
    }

    hub->serviceAlive.store(false, std::memory_order_release);
    hub->servicePid.store(0, std::memory_order_release);
    hub->lastHeartbeat.store(0, std::memory_order_release);
    engine_stop();
    return 0;
}
