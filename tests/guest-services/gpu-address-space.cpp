#include "../../app/src/main/cpp/GuestGpuAddressSpace.hpp"
#include <cassert>
#include <cstdio>

struct Backing { uint32_t handle; uint64_t address, size; };
using Space = pjdv::GuestGpuAddressSpace<Backing>;
static constexpr uint32_t Page = 0x1000, BigPage = 0x10000;
static constexpr uint64_t Start = 0x10000, Split = 0x20000, End = 0x60000;

int main() {
    Space defaults, space;
    std::array<Space::VaRegion, 2> regions{};
    assert(!defaults.regions(regions));
    uint64_t value = UINT64_MAX;
    assert(!defaults.resolve(0, 1, value) && value == UINT64_MAX);
    assert(defaults.reserve(1, Page, 0, value));
    assert(!defaults.initialize(0));
    assert(defaults.initialize(BigPage) && defaults.regions(regions));
    assert(regions[0].offset == (0x20000ULL << 10) && regions[0].pageSize == Page);
    assert(regions[1].offset == (1ULL << 34) && regions[1].pageSize == 0x20000);
    assert(regions[0].offset + regions[0].pages * Page == regions[1].offset);
    assert(regions[1].offset + regions[1].pages * regions[1].pageSize == (1ULL << 37));
    assert(space.initialize(0x30000) && space.initialize(BigPage, Start, Split, Split));
    assert(space.initialize(BigPage, Start + 1, End, Split));
    assert(space.initialize(BigPage, Start, UINT64_MAX, Split));
    assert(!space.initialize(BigPage, Start, End, Split));
    assert(space.regions(regions) && regions[0].pages == 16 && regions[1].pages == 4);

    uint64_t reserve = 0x4000;
    assert(!space.reserve(4, Page, 0, reserve) && reserve == Start);
    uint64_t inside = Start + Page;
    assert(space.reserve(1, Page, 1, inside));
    uint64_t small = 0;
    assert(!space.reserve(1, Page, 0, small) && small == Start + 4 * Page);
    auto backing = std::make_shared<Backing>(Backing{4, 0x900000, 4 * Page});
    std::weak_ptr<Backing> retained = backing;
    uint64_t gpu = Start, cpu = 0;
    assert(!space.map(1, 0xff, backing, Page, Page, 0, Page, gpu));
    gpu += Page;
    assert(!space.map(5, UINT32_MAX, backing, Page, 0, Page, Page + 15, gpu));
    assert(space.resolve(Start + Page - 1, 4, cpu) && cpu == backing->address + Page - 1);
    assert(!space.resolve(Start + 2 * Page, 16, cpu));
    assert(space.map(1, 0, backing, Page, 0, Page, Page, gpu));
    assert(space.map(0x100, 0, nullptr, 0, 0, 0, Page, gpu) == 1);
    assert(space.resolve(gpu, 1, cpu) && cpu == backing->address + Page);
    assert(space.map(0, 0, backing, Page, Page, UINT64_MAX, Page, gpu));
    assert(space.map(0, 0, backing, Page, BigPage, 0, Page, gpu));

    uint64_t alias = 0;
    assert(!space.map(0, 0, backing, Page, 0, 0, 0, alias) && alias == small + Page);
    assert(space.resolve(alias + 2 * Page, 50, cpu) && cpu == backing->address + 2 * Page);
    assert(!defaults.resolve(alias, 1, cpu));
    assert(!space.resolve(UINT64_MAX, 1, cpu) && !space.resolve(alias, UINT64_MAX, cpu));
    assert(!space.resolve(alias, 0, cpu));
    uint64_t fixed = End - Page;
    assert(space.map(1, 0, backing, Page, 0, 0, Page, fixed));
    fixed = 3 * Page;
    assert(space.reserve(1, Page, 0, fixed));
    assert(space.reserve(UINT32_MAX, BigPage, 0, fixed));
    assert(space.freeSpace(reserve, 3, Page));
    backing.reset();
    assert(!retained.expired());
    assert(!space.freeSpace(reserve, 4, Page) && !space.resolve(Start, 1, cpu));
    assert(space.freeSpace(reserve, 4, Page) && !retained.expired());
    assert(!space.unmap(alias) && retained.expired() && space.unmap(alias));
    assert(!space.freeSpace(small, 1, Page));

    uint64_t sparse = Split;
    assert(space.reserve(1, Page, 2, sparse) && !space.reserve(2, BigPage, 3, sparse));
    assert(!space.resolve(sparse, 1, cpu));
    auto big = std::make_shared<Backing>(Backing{8, 0xa01000, BigPage});
    gpu = sparse + BigPage;
    assert(!space.map(1, 0, big, BigPage, 0, 0, BigPage, gpu));
    assert(space.resolve(gpu, BigPage, cpu) && cpu == big->address);
    assert(!space.unmap(gpu) && !space.resolve(gpu, 1, cpu));
    assert(!space.freeSpace(sparse, 2, BigPage));
    assert(!space.map(0, 0, big, BigPage, 0, 0, 0, gpu) && gpu == Split);
    assert(!space.unmap(gpu));

    auto wrap = std::make_shared<Backing>(Backing{12, UINT64_MAX - Page + 1, 2 * Page});
    assert(space.map(0, 0, wrap, Page, Page, 0, 0, gpu));
    assert(!space.map(0, 0, wrap, Page, Page, 0, Page, gpu));
    assert(space.resolve(gpu + Page - 1, 1, cpu) && cpu == UINT64_MAX);
    assert(!space.unmap(gpu));
    puts("GPU address-space ranges, mappings, sparse holes, bounds and NvMap retention passed");
}
