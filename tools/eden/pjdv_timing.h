// The display thread is the only writer. JNI starts and drains a bounded capture.
#pragma once
#include <atomic>
#include <cstdint>
#include <mutex>
#include <vector>

namespace PjdvTiming {
inline std::atomic<bool> enabledDevice{false};
inline std::atomic<unsigned> active{0};
inline unsigned generation{};
inline std::mutex guard;
inline std::vector<std::int64_t> timestamps;
inline bool failed{};

inline void begin() {
    std::lock_guard lock(guard);
    timestamps.clear();
    timestamps.reserve(32768);
    failed = false;
    active.store(++generation);
}

inline void append(unsigned session, std::uint64_t time) {
    std::lock_guard lock(guard);
    if (session == 0 || session != active.load()) return;
    if (time == 0 || timestamps.size() >= 32768) {
        failed = true;
        return;
    }
    if (time < INT64_MAX) timestamps.push_back(static_cast<std::int64_t>(time));
}

inline std::vector<std::int64_t> finish() {
    std::lock_guard lock(guard);
    active.store(0);
    if (failed) timestamps.clear();
    std::vector<std::int64_t> result;
    timestamps.swap(result);
    return result;
}
} // namespace PjdvTiming
