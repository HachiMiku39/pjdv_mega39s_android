// The compositor is invoked at guest cadence, including genuinely 30/20fps guests.
#include "../../tools/eden/pjdv_display_policy.h"
#include <cassert>
#include <iostream>
static int run(int source, int target, bool jitter) {
    PjdvDisplay::PresentClock clock;
    int output = 0;
    constexpr int times = 12;
    for (int i = 0; i < source * times; ++i) {
        auto ns = std::chrono::nanoseconds(1000000000LL + i * 1000000000LL / source +
                     (jitter ? (i % 3 - 1) * 800000LL : 0));
        output += clock.allow(std::chrono::steady_clock::time_point(ns), target, 1);
    }
    return output;
}
int main() {
    for (bool jitter : {false,true})
        for (int source : {20,30,60,120}) {
            const int seen = run(source,30,jitter);
            assert(std::abs(seen - std::min(source,30) * 12) <= 1);
            assert(run(source,60,jitter) == source * 12); // 60 mode follows normal VI/speed limit.
        }
    PjdvDisplay::PresentClock clock;
    auto now = std::chrono::steady_clock::now();
    assert(clock.allow(now,30,1));
    assert(!clock.allow(now + std::chrono::milliseconds(16),30,1));
    assert(clock.allow(now + std::chrono::milliseconds(18),30,2));
    assert(clock.allow(now + std::chrono::seconds(100),30,2));
    assert(!clock.allow(now + std::chrono::seconds(100) + std::chrono::milliseconds(1),30,2));
    std::cout << "guest 20/30/60/120, jitter, long pause and session change passed\n";
}
