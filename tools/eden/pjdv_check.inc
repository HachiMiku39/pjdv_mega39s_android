// The signal is for the same submission that produced the main frame. Wait
// only inside the presentation window. Back off immediately on queue pressure.
if (frame->pjdv_complete && frame->pjdv_tick && phys_ns && main_vsync && qsize < 2) {
    auto& master = scheduler.GetMasterSemaphore();
    const auto limit = main_vsync + phys_ns / 4;
    const auto budget = now_ns < limit ? (std::min)(limit - now_ns, phys_ns * 7 / 8) : 0;
    if (master.PjdvTryComplete(frame->pjdv_tick, budget)) {
        frame->pjdv_probe.Invalidate();
        frame->pjdv_complete = PjdvHud::consistent(frame->pjdv_probe.Mapped());
        static std::atomic<unsigned> checked{}, rejected{};
        if (!frame->pjdv_complete) rejected.fetch_add(1, std::memory_order_relaxed);
        const auto n = checked.fetch_add(1, std::memory_order_relaxed) + 1;
        if (n == 1 || n % 300 == 0) {
            __android_log_print(ANDROID_LOG_INFO, "PJDVNote", "HUD checked=%u rejected=%u",
                                n, rejected.load(std::memory_order_relaxed));
        }
        clock_gettime(CLOCK_MONOTONIC, &pjdv_ts);
        const std::uint64_t done_ns = static_cast<std::uint64_t>(pjdv_ts.tv_sec) * 1000000000ULL +
                                      static_cast<std::uint64_t>(pjdv_ts.tv_nsec);
        if (done_ns > limit) frame->pjdv_complete = false;
    } else {
        frame->pjdv_complete = false;
    }
} else {
    frame->pjdv_complete = false;
}
