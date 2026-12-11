#include "../../app/src/main/cpp/GuestFrameMailbox.h"
#include "../../app/src/main/cpp/GuestNvnDispatch.hpp"
#include <cassert>
#include <cstring>
#include <iostream>
#include <set>

int main() {
    using D = pjdv::GuestNvnDispatch;
    D d;
    std::vector<uint8_t> ram(4096);
    std::set<uint64_t> watches;
    std::vector<D::Present> events;
    auto read = [&](uint64_t p, void *destination, size_t size) {
        if (p > ram.size() || size > ram.size() - p)
            return false;
        std::memcpy(destination, ram.data() + p, size);
        return true;
    };
    auto watch = [&](uint64_t pc) {
        if (pc < 0x2000 || pc > 0xc000 || pc % 4)
            return false;
        watches.insert(pc);
        return true;
    };
    auto call = [&](uint64_t pc, D::Args args = {}, uint64_t thread = 1, uint64_t sp = 0xc800,
                    uint64_t link = 0x6000) {
        d.call(thread, pc, sp, link, args, read, watch, [&](const auto &p) { events.push_back(p); });
    };
    auto resolve = [&](uint64_t source, const char *name, uint64_t pc) {
        std::strcpy(reinterpret_cast<char *>(ram.data() + 32), name);
        call(source, source == 0x2000 ? D::Args{32} : D::Args{1234, 32});
        call(0x6000, {pc}, 2); // Other thread at same LR and numeric SP cannot resolve ours.
        assert(!watches.count(pc));
        call(0x6000, {pc});
        assert(watches.count(pc));
    };
    auto returned = [&](uint64_t pc, D::Args args, uint64_t value = 0) {
        call(pc, args);
        call(0x6000, {value});
    };
    d.bootstrap(0x2000, watch);
    resolve(0x2000, "nvnDeviceGetProcAddress", 0x2020);
    resolve(0x2020, "nvnDeviceInitialize", 0x2024);
    resolve(0x2020, "nvnQueueInitialize", 0x2028);
    resolve(0x2020, "nvnWindowBuilderSetTextures", 0x202c);
    resolve(0x2020, "nvnWindowInitialize", 0x2030);
    resolve(0x2020, "nvnWindowAcquireTexture", 0x2034);
    resolve(0x2020, "nvnQueueSubmitCommands", 0x2038);
    resolve(0x2020, "nvnQueuePresentTexture", 0x203c);
    // Unknowns/invalid names never receive a replacement function address.
    std::strcpy(reinterpret_cast<char *>(ram.data() + 32), "nvnOtherRealSdkCall");
    returned(0x2020, {0, 32}, 0x2040);
    returned(0x2020, {0, UINT64_MAX}, 0x2044);
    assert(!watches.count(0x2040) && !watches.count(0x2044));
    constexpr uint64_t builder = 0x100, window = 0x200, queue = 0x300;
    uint64_t textures[]{0x498, 0x508};
    std::memcpy(ram.data() + 0x600, textures, sizeof(textures));
    returned(0x2024, {0x40, 0x80}, 0x100); // Low 8 bits hold the boolean result.
    assert(d.counts.devices == 0);
    returned(0x2024, {0x40, 0x80}, 1);
    returned(0x2028, {queue}, 1);
    returned(0x202c, {builder, 2, 0x600});
    returned(0x2030, {window, builder}, 1);
    returned(0x203c, {queue, window, 1});
    assert(events.empty());
    call(0x2034, {window, 0x900, 0x700});
    uint32_t selected = 1;
    std::memcpy(ram.data() + 0x700, &selected, sizeof(selected)); // written by the real guest callee
    call(0x6000, {0});
    returned(0x2038, {queue, 1, 0x680});
    returned(0x203c, {queue, window, 1});
    returned(0x203c, {queue, window, 1});
    assert(events.size() == 1 && events[0].texture == textures[1] && events[0].queue == queue);
    assert(d.counts.resolved == 8 && d.counts.windows == 1 && d.counts.submits == 1 && d.counts.presentCalls == 3);
    GuestFrameMailbox inbox;
    auto epoch = inbox.begin();
    GuestFrameMailbox::Key key{epoch, window, textures[1], 1};
    assert(!inbox.present(key)); // Real NVN present alone is not a GPU write.
    auto prepare = [](const GuestWindowImages::Target &) { return true; };
    assert(inbox.prepare(key, prepare));
    assert(!inbox.present({epoch, window, textures[0], 1}));
    assert(inbox.present(key) && inbox.ready.size() == 1);
    assert(!inbox.present(key));
    inbox.end(epoch);
    auto next = inbox.begin();
    assert(next != epoch && inbox.ready.empty() && !inbox.prepare(key, prepare));
    resolve(0x2020, "nvnTextureBuilderSetDefaults", 0x2100);
    resolve(0x2020, "nvnTextureBuilderSetSize2D", 0x2104);
    resolve(0x2020, "nvnTextureBuilderSetFormat", 0x2108);
    resolve(0x2020, "nvnTextureInitialize", 0x210c);
    resolve(0x2020, "nvnCommandBufferBeginRecording", 0x2110);
    resolve(0x2020, "nvnCommandBufferEndRecording", 0x2114);
    resolve(0x2020, "nvnCommandBufferClearTexture", 0x2118);
    resolve(0x2020, "nvnCommandBufferDrawArrays", 0x211c);
    constexpr uint64_t tb = 0x350, cmd = 0x438, handle = 0x204ac0;
    returned(0x2100, {tb});
    returned(0x2104, {tb, 1280, 720});
    returned(0x2108, {tb, 0x25});
    returned(0x210c, {textures[1], tb}, 1);
    const int32_t region[] = {0, 0, 0, 1280, 720, 1};
    const pjdv::GuestClearTimeline::Color color{.125f, .25f, .75f, 1.f};
    std::memcpy(ram.data() + 0x800, region, sizeof(region));
    std::memcpy(ram.data() + 0x868, &handle, sizeof(handle));
    for (bool drawAfter : {false, true}) {
        std::memcpy(ram.data() + 0x840, color.data(), sizeof(color));
        returned(0x2034, {window, 0x900, 0x700}, 0);
        returned(0x2110, {cmd});
        returned(0x2118, {cmd, textures[1], 0, 0x800, 0x840, 15});
        std::memset(ram.data()+0x840, 0, sizeof(color));
        if (drawAfter) returned(0x211c, {cmd, 4, 0, 3});
        returned(0x2114, {cmd}, handle);
        returned(0x2038, {queue, 1, 0x868});
        returned(0x203c, {queue, window, 1});
        assert(events.size() == (drawAfter ? 3 : 2));
        assert(events.back().clear.has_value() == !drawAfter);
        if (!drawAfter) assert(*events.back().clear == color);
    }
    std::cout << "NVN guest ABI and GPU mailbox passed\n";
}
