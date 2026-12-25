#pragma once
#include <atomic>
#include <cstdint>

namespace PjdvOfflineNotice {
// The Android single-title frontend has no blocking error applet. For this
// specific service error notify the UI and finish the error display, leaving
// the failed request and the game's own result handling unchanged.
inline std::atomic_bool pending{false};
inline bool notify(std::uint64_t title, std::uint32_t raw) {
    if (title != 0x0100F3100DA46000ULL || raw != 0x00120438u) return false;
    pending.store(true, std::memory_order_release);
    return true;
}
inline bool take() {
    return pending.exchange(false, std::memory_order_acq_rel);
}
}
