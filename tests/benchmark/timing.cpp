#include "../../tools/eden/pjdv_timing.h"
#include <cassert>
#include <thread>
int main() {
    using namespace PjdvTiming;
    // Basic session isolation and backward compatibility
    begin();
    const auto old = active.load();
    append(old, 100);
    assert(finish() == std::vector<std::int64_t>{100});
    begin();
    std::thread late([&] { for(int i=0; i<5000; ++i) append(old, i); });
    append(active.load(), 200);
    late.join();
    assert(finish() == std::vector<std::int64_t>{200});

    // Overflow at MAX_RECORDS + 1 fails cleanly
    begin();
    for(std::size_t i=0; i<=MAX_RECORDS; ++i) append(active.load(), i+1);
    assert(finish().empty());

    // 215s @ 120 Hz fits comfortably inside MAX_RECORDS
    begin();
    for(std::size_t i=0; i<25800; ++i) append(active.load(), (i+1) * 8333333ULL);
    auto hr = finish();
    assert(hr.size() == 25800);

    // Zero timestamp marks capture invalid
    begin();
    append(active.load(), 1);
    append(active.load(), 0);
    assert(finish().empty());

    // presentID correlation, out-of-order return, and duplicate suppression
    begin();
    const auto s = active.load();
    const auto gen = swapchainGen.load();
    const auto src1 = recordMainFrame();
    const auto src2 = recordMainFrame();
    onSubmit(s, gen, 10, src1, FrameKind::Main);
    onSubmit(s, gen, 11, src2, FrameKind::ExtraNote);
    // Out-of-order return
    appendWithMeta(s, gen, 11, 2000);
    appendWithMeta(s, gen, 10, 1000);
    // Duplicate presentID should be ignored
    appendWithMeta(s, gen, 10, 1000);
    auto recs = finishRecords();
    assert(recs.size() == 2);
    assert(recs[0].actual_present_ns == 1000 && recs[0].source_id == src1 &&
           recs[0].kind == static_cast<std::uint8_t>(FrameKind::Main));
    assert(recs[1].actual_present_ns == 2000 && recs[1].source_id == src2 &&
           recs[1].kind == static_cast<std::uint8_t>(FrameKind::ExtraNote));

    // Swapchain recreation invalidates stale pending entries
    begin();
    const auto s2 = active.load();
    const auto oldGen = swapchainGen.load();
    onSubmit(s2, oldGen, 50, 999, FrameKind::Main);
    const auto newGen = onSwapchainCreated();
    assert(newGen > oldGen);
    appendWithMeta(s2, oldGen, 50, 5000);
    auto afterSwitch = finishRecords();
    assert(afterSwitch.size() == 1);
    assert(afterSwitch[0].kind == static_cast<std::uint8_t>(FrameKind::Unknown));
    assert(afterSwitch[0].source_id == 0);

    // Metadata table overflow evicts oldest metadata and MUST NOT wipe valid timestamps
    begin();
    const auto s3 = active.load();
    const auto gen3 = swapchainGen.load();
    for (std::uint32_t i = 1; i <= static_cast<std::uint32_t>(MAX_PENDING + 100); ++i) {
        onSubmit(s3, gen3, i, i, FrameKind::Main);
    }
    assert(droppedMetaCount.load() == 100);
    // Append a valid timestamp for the newest submitted ID
    appendWithMeta(s3, gen3, static_cast<std::uint32_t>(MAX_PENDING + 100), 9000);
    auto survived = finishRecords();
    assert(survived.size() == 1);
    assert(survived[0].actual_present_ns == 9000);
    assert(survived[0].source_id == MAX_PENDING + 100);
    assert(survived[0].kind == static_cast<std::uint8_t>(FrameKind::Main));

    // Thread-local handoff from PresentManager to Swapchain::Present consumes once
    setCurrentPresentMeta(42, FrameKind::Main);
    auto taken = takeCurrentPresentMeta();
    assert(taken.first == 42 && taken.second == FrameKind::Main);
    auto second = takeCurrentPresentMeta();
    assert(second.first == 0 && second.second == FrameKind::Unknown);

    // PresentPacer: 120 Hz panel @ 60 FPS blocks early 8.3 ms flip without slipping late
    PresentPacer pacer;
    constexpr std::uint64_t R120 = 8333333ULL;
    pacer.observeActual(1, 100000000ULL);
    // Submitted 2 ms after previous actual present -> target is +16.67 ms, desired is +12.50 ms
    const auto d1 = pacer.nextDesired(1, 102000000ULL, R120, 60);
    assert(d1 == 100000000ULL + R120 * 2 - R120 / 2);
    // Next frame submitted shortly after -> advances cleanly by another 2 VSyncs
    const auto d2 = pacer.nextDesired(1, 118000000ULL, R120, 60);
    assert(d2 == 100000000ULL + R120 * 4 - R120 / 2);
    // Triple-buffered latency: actualPresentTime is 28 ms behind nowNs -> snaps forward to phase grid
    pacer.reset(1);
    pacer.observeActual(1, 100000000ULL);
    const auto tb1 = pacer.nextDesired(1, 128000000ULL, R120, 60);
    // 100 + 2*R120 = 116.67 (past), 100 + 4*R120 = 133.33 (> 128 + 4.17 = 132.17)
    assert(tb1 == 100000000ULL + R120 * 4 - R120 / 2);
    // Immediate back-to-back submission advances by one 60 FPS period (no 8.3 ms early flip)
    const auto tb2 = pacer.nextDesired(1, 129000000ULL, R120, 60);
    assert(tb2 == 100000000ULL + R120 * 6 - R120 / 2);
    // Hitch / stall (far behind) -> returns 0 (never delays a late frame)
    assert(pacer.nextDesired(1, 500000000ULL, R120, 60) == 0);
    // 60 Hz panel -> no-op
    pacer.observeActual(1, 300000000ULL);
    assert(pacer.nextDesired(1, 302000000ULL, 16666667ULL, 60) == 0);
    // 90 Hz panel -> non-integer ratio, no-op
    assert(pacer.nextDesired(1, 302000000ULL, 11111111ULL, 60) == 0);
    // Swapchain recreation resets anchor cleanly
    assert(pacer.nextDesired(2, 302000000ULL, R120, 60) == 0);

    return 0;
}
