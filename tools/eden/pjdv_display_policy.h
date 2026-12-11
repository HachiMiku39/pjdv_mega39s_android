// PJDV single-title Android display policy. The guest speed limiter remains at 100%.
#pragma once
#include <atomic>
#include <chrono>
#include <cstdint>

namespace PjdvDisplay {
inline std::atomic<int> height{0};
inline std::atomic<int> fps{0};
inline std::atomic<std::uint64_t> presents{0};
inline std::atomic<unsigned> generation{0};

class PresentClock {
    using Clock = std::chrono::steady_clock;
    Clock::time_point due{};
    unsigned session{};
public:
    bool allow(Clock::time_point now, int target, unsigned current) {
        if (target != 30) {
            due = {};
            return true;
        }
        constexpr std::chrono::nanoseconds period{33333333};
        constexpr std::chrono::milliseconds jitter{2};
        if (current != session || due == Clock::time_point{} || now > due + period) {
            session = current;
            due = now + period;
            return true;
        }
        if (now + jitter < due) return false;
        due += period;
        return true;
    }
};
}
