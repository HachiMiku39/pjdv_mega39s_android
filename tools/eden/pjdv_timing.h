// Bounded frame-timing history and per-frame diagnostic metadata.
// Present thread reads/writes timing history; JNI starts/drains a capture and reads atomic counters.
#pragma once
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <deque>
#include <mutex>
#include <unordered_map>
#include <utility>
#include <vector>

namespace PjdvTiming {
enum class FrameKind : std::uint8_t {
    Unknown = 0,
    Main = 1,
    ExtraNote = 2,
};

struct PresentRecord {
    std::uint32_t swapchain_gen{};
    std::uint32_t present_id{};
    std::uint64_t source_id{};
    std::int64_t actual_present_ns{};
    std::uint8_t kind{};
};

inline constexpr std::size_t MAX_RECORDS = 65536;
inline constexpr std::size_t MAX_PENDING = 2048;
inline constexpr std::uint32_t MAX_COALESCED_ID_LAG = 256;

inline std::atomic<bool> enabledDevice{false};
inline std::atomic<bool> pacingEnabled{false};
inline std::atomic<std::uint64_t> refreshDurationNs{0};
inline std::atomic<std::uint64_t> physicalRefreshNs{0};
inline std::atomic<std::uint64_t> lastMainTargetVsyncNs{0};
inline std::atomic<std::uint64_t> pacedFrames{0};
inline std::atomic<std::uint64_t> skippedPaceFrames{0};
// One-shot read-only Draw probe: 0=off, 1=armed, 2=capturing, 3=done
inline std::atomic<int> drawProbeState{0};
inline std::atomic<std::uint32_t> drawProbeCount{0};
inline std::atomic<unsigned> active{0};
inline std::atomic<std::uint64_t> mainFrames{0};
inline std::atomic<std::uint64_t> extraNoteFrames{0};
inline std::atomic<std::uint64_t> actualPresentCount{0};
inline std::atomic<std::uint64_t> droppedMetaCount{0};
inline std::atomic<std::int64_t> lastPresentNs{0};
inline std::atomic<std::uint32_t> swapchainGen{1};
inline std::atomic<std::uint64_t> nextSourceId{0};
inline std::atomic<bool> failedAtomic{false};

inline unsigned generation{};
inline std::mutex guard;
inline std::vector<std::int64_t> timestamps;
inline std::vector<PresentRecord> records;
inline std::unordered_map<std::uint64_t, PresentRecord> pendingById;
inline std::deque<std::uint64_t> pendingOrder;
inline std::unordered_map<std::uint64_t, std::int64_t> seenByKey;
inline bool failed{};

// Thread-local handoff from PresentManager::CopyToSwapchainImpl to Swapchain::Present
// on the exact same present thread, avoiding cross-thread races on nextSourceId.
inline std::pair<std::uint64_t, FrameKind>& currentPresentMetaSlot() {
    static thread_local std::pair<std::uint64_t, FrameKind> slot{0, FrameKind::Unknown};
    return slot;
}

inline void setCurrentPresentMeta(std::uint64_t sourceId, FrameKind kind) {
    currentPresentMetaSlot() = {sourceId, kind};
}

inline std::pair<std::uint64_t, FrameKind> takeCurrentPresentMeta() {
    auto& slot = currentPresentMetaSlot();
    const auto out = slot;
    slot = {0, FrameKind::Unknown};
    return out;
}

inline std::uint64_t makeKey(std::uint32_t scGen, std::uint32_t presentId) {
    return (static_cast<std::uint64_t>(scGen) << 32) | presentId;
}

inline std::uint64_t recordMainFrame() {
    mainFrames.fetch_add(1, std::memory_order_relaxed);
    return nextSourceId.fetch_add(1, std::memory_order_relaxed) + 1;
}

inline void recordExtraNoteFrame() {
    extraNoteFrames.fetch_add(1, std::memory_order_relaxed);
}

inline std::uint32_t onSwapchainCreated() {
    const auto gen = swapchainGen.fetch_add(1, std::memory_order_relaxed) + 1;
    refreshDurationNs.store(0, std::memory_order_relaxed);
    std::lock_guard lock(guard);
    pendingById.clear();
    pendingOrder.clear();
    return gen;
}

// Aligns 60 FPS presents onto every Nth hardware VSync on integer-multiple panels (e.g. 120 Hz -> 2 VSyncs)
// using desiredPresentTime = targetVsync - refresh/2 per VK_GOOGLE_DISPLAY_TIMING semantics.
// Never delays a late frame or touches non-integer panels (like 90 Hz).
class PresentPacer {
    std::uint64_t lastActualNs{};
    std::uint64_t lastDesiredTargetNs{};
    std::uint32_t sessionGen{};

public:
    void reset(std::uint32_t scGen = 0) {
        lastActualNs = 0;
        lastDesiredTargetNs = 0;
        sessionGen = scGen;
    }

    void observeActual(std::uint32_t scGen, std::uint64_t actualNs) {
        if (scGen != sessionGen) {
            reset(scGen);
        }
        if (actualNs > lastActualNs) {
            lastActualNs = actualNs;
        }
    }

    std::uint64_t nextDesired(std::uint32_t scGen, std::uint64_t nowNs,
                              std::uint64_t refreshNs, int targetFps) {
        if (scGen != sessionGen) {
            reset(scGen);
        }
        if (refreshNs == 0 || targetFps != 60) return 0;
        // Require integer refresh multiple >= 2 (e.g., 120 Hz -> 2, 180 Hz -> 3; reject 60 Hz & 90 Hz).
        const double ratio = 1e9 / (static_cast<double>(refreshNs) * static_cast<double>(targetFps));
        const int multiple = static_cast<int>(ratio + 0.5);
        if (multiple < 2 || std::abs(ratio - static_cast<double>(multiple)) > 0.08) return 0;

        const std::uint64_t periodNs = refreshNs * static_cast<std::uint64_t>(multiple);
        if (lastActualNs == 0 || nowNs == 0) return 0;

        // Re-anchor cleanly if timestamps diverged wildly (e.g. clock domain mismatch or long pause).
        if (lastActualNs > nowNs + periodNs * 8 || nowNs > lastActualNs + periodNs * 16) {
            lastDesiredTargetNs = 0;
            return 0;
        }

        // Snap forward onto the hardware VSync phase grid anchored at lastActualNs.
        // Handles triple-buffered pipelines where actualPresentTime is 1-3 frames behind nowNs.
        const std::uint64_t minTarget = nowNs + (refreshNs / 2);
        std::uint64_t targetVsync = lastActualNs + periodNs;
        if (targetVsync <= minTarget) {
            const std::uint64_t steps = ((minTarget - lastActualNs) / periodNs) + 1;
            targetVsync = lastActualNs + steps * periodNs;
        }
        // Keep consecutive submissions at least one 60 FPS period apart (prevents 8.3 ms early flips).
        if (lastDesiredTargetNs >= targetVsync) {
            targetVsync = lastDesiredTargetNs + periodNs;
        }
        // Cap lookahead so pacing never stalls or builds up input lag.
        if (targetVsync > nowNs + periodNs * 4) {
            return 0;
        }

        lastDesiredTargetNs = targetVsync;
        lastMainTargetVsyncNs.store(targetVsync, std::memory_order_relaxed);
        // Subtract half a refresh cycle so minor clock drift never slips to the next VSync,
        // while strictly blocking early flips on the preceding half-VSync (8.3 ms).
        return targetVsync - (refreshNs / 2);
    }

    // Schedules an ExtraNote half-frame exactly one refresh cycle after the last Main frame.
    // Returns 0 if no anchor exists or if the half-VSync window has already passed (caller should drop).
    std::uint64_t nextDesiredExtra(std::uint64_t nowNs, std::uint64_t refreshNs) const {
        if (refreshNs == 0 || nowNs == 0) return 0;
        const std::uint64_t mainVsync = lastMainTargetVsyncNs.load(std::memory_order_relaxed);
        if (mainVsync == 0) return 0;
        const std::uint64_t targetVsync = mainVsync + refreshNs;
        if (nowNs + (refreshNs / 2) > targetVsync) return 0;
        if (targetVsync > nowNs + refreshNs * 8) return 0;
        return targetVsync - (refreshNs / 2);
    }
};

inline void begin() {
    std::lock_guard lock(guard);
    timestamps.clear();
    timestamps.reserve(MAX_RECORDS);
    records.clear();
    records.reserve(MAX_RECORDS);
    pendingById.clear();
    pendingOrder.clear();
    seenByKey.clear();
    failed = false;
    failedAtomic.store(false, std::memory_order_relaxed);
    actualPresentCount.store(0, std::memory_order_relaxed);
    droppedMetaCount.store(0, std::memory_order_relaxed);
    lastPresentNs.store(0, std::memory_order_relaxed);
    active.store(++generation, std::memory_order_release);
}

inline void onSubmit(unsigned session, std::uint32_t scGen, std::uint32_t presentId,
                     std::uint64_t sourceId, FrameKind kind) {
    if (session == 0 || session != active.load(std::memory_order_acquire) || presentId == 0) return;
    std::lock_guard lock(guard);
    if (session != active.load(std::memory_order_relaxed)) return;
    if (scGen != swapchainGen.load(std::memory_order_relaxed)) return;
    const std::uint64_t key = makeKey(scGen, presentId);
    if (auto existing = pendingById.find(key); existing != pendingById.end()) {
        existing->second.source_id = sourceId;
        existing->second.kind = static_cast<std::uint8_t>(kind);
        return;
    }
    // Evict oldest pending metadata entry rather than discarding the entire timestamp capture.
    while (pendingById.size() >= MAX_PENDING && !pendingOrder.empty()) {
        const auto oldestKey = pendingOrder.front();
        pendingOrder.pop_front();
        if (pendingById.erase(oldestKey) > 0) {
            droppedMetaCount.fetch_add(1, std::memory_order_relaxed);
        }
    }
    while (pendingOrder.size() > MAX_PENDING * 2 && !pendingOrder.empty()) {
        if (pendingById.find(pendingOrder.front()) != pendingById.end()) break;
        pendingOrder.pop_front();
    }
    PresentRecord meta{};
    meta.swapchain_gen = scGen;
    meta.present_id = presentId;
    meta.source_id = sourceId;
    meta.kind = static_cast<std::uint8_t>(kind);
    pendingById.emplace(key, meta);
    pendingOrder.push_back(key);
}

inline void appendWithMeta(unsigned session, std::uint32_t scGen, std::uint32_t presentId,
                           std::uint64_t time) {
    if (session == 0 || session != active.load(std::memory_order_acquire)) return;
    std::lock_guard lock(guard);
    if (session != active.load(std::memory_order_relaxed)) return;
    if (time == 0 || time >= static_cast<std::uint64_t>(INT64_MAX)) {
        failed = true;
        failedAtomic.store(true, std::memory_order_relaxed);
        return;
    }
    const auto ts = static_cast<std::int64_t>(time);
    const std::uint64_t key = makeKey(scGen, presentId);
    if (presentId != 0) {
        if (seenByKey.find(key) != seenByKey.end()) return; // deduplicate repeated history entries
    }
    if (timestamps.size() >= MAX_RECORDS) {
        failed = true;
        failedAtomic.store(true, std::memory_order_relaxed);
        return;
    }
    PresentRecord rec{};
    rec.swapchain_gen = scGen;
    rec.present_id = presentId;
    rec.actual_present_ns = ts;
    if (auto it = pendingById.find(key); it != pendingById.end()) {
        rec.source_id = it->second.source_id;
        rec.kind = it->second.kind;
        pendingById.erase(it);
    } else {
        rec.kind = static_cast<std::uint8_t>(FrameKind::Unknown);
    }
    // Prune older un-returned entries from the same swapchain that the compositor coalesced.
    while (!pendingOrder.empty()) {
        const std::uint64_t oldKey = pendingOrder.front();
        const std::uint32_t oldGen = static_cast<std::uint32_t>(oldKey >> 32);
        const std::uint32_t oldId = static_cast<std::uint32_t>(oldKey & 0xFFFFFFFFULL);
        if (pendingById.find(oldKey) == pendingById.end()) {
            pendingOrder.pop_front();
            continue;
        }
        if (oldGen == scGen && presentId > oldId && (presentId - oldId) > MAX_COALESCED_ID_LAG) {
            pendingById.erase(oldKey);
            pendingOrder.pop_front();
            continue;
        }
        break;
    }
    if (presentId != 0) seenByKey.emplace(key, ts);
    timestamps.push_back(ts);
    records.push_back(rec);
    actualPresentCount.fetch_add(1, std::memory_order_relaxed);
    lastPresentNs.store(ts, std::memory_order_relaxed);
}

// Backward-compatible overload used by existing unit tests and simple callers.
inline void append(unsigned session, std::uint64_t time) {
    appendWithMeta(session, swapchainGen.load(std::memory_order_relaxed), 0, time);
}

inline std::vector<std::int64_t> finish() {
    std::lock_guard lock(guard);
    active.store(0, std::memory_order_release);
    pendingById.clear();
    pendingOrder.clear();
    seenByKey.clear();
    if (failed) {
        timestamps.clear();
        records.clear();
        return {};
    }
    std::vector<std::int64_t> result;
    timestamps.swap(result);
    records.clear();
    std::sort(result.begin(), result.end());
    result.erase(std::unique(result.begin(), result.end()), result.end());
    return result;
}

inline std::vector<PresentRecord> finishRecords() {
    std::lock_guard lock(guard);
    active.store(0, std::memory_order_release);
    pendingById.clear();
    pendingOrder.clear();
    seenByKey.clear();
    if (failed) {
        timestamps.clear();
        records.clear();
        return {};
    }
    std::vector<PresentRecord> result;
    records.swap(result);
    timestamps.clear();
    std::sort(result.begin(), result.end(), [](const PresentRecord& a, const PresentRecord& b) {
        if (a.actual_present_ns != b.actual_present_ns) return a.actual_present_ns < b.actual_present_ns;
        if (a.swapchain_gen != b.swapchain_gen) return a.swapchain_gen < b.swapchain_gen;
        return a.present_id < b.present_id;
    });
    return result;
}
} // namespace PjdvTiming
