#pragma once

#include <algorithm>
#include <array>
#include <cstdint>
#include <limits>
#include <memory>

namespace pjdv {

// All calls run on the guest CPU worker. A service may keep a reference after
// the calling process closes the handle. Pages only unlock after both let go.
class GuestTransferMemory {
public:
    struct Region { uint64_t address, size; uint32_t permissions; };
    using Reference = std::shared_ptr<const Region>;

    uint32_t create(uint64_t address, uint64_t size, uint32_t permissions) {
        if ((address & 4095) || (size & 4095) || !validSpan(address, size) ||
            (permissions != 0 && permissions != 1 && permissions != 3) ||
            overlaps(address, size) || nextHandle == 0x2b000000) return 0;
        for (auto& slot : slots) {
            if (slot.region) continue;
            slot.region = std::make_shared<Region>(Region{address, size, permissions});
            slot.handle = nextHandle++;
            slot.open = true;
            ++active;
            return slot.handle;
        }
        return 0;
    }
    Reference retain(uint32_t handle) const {
        for (const auto& slot : slots)
            if (slot.open && slot.handle == handle) return slot.region;
        return {};
    }
    bool has(uint32_t handle) const { return static_cast<bool>(retain(handle)); }
    bool close(uint32_t handle) {
        for (auto& slot : slots) {
            if (slot.open && slot.handle == handle) {
                slot.open = false;
                ++pending;
                return true;
            }
        }
        return false;
    }

    template<typename OnRelease> void collect(OnRelease release) {
        if (!pending) return;
        for (auto& slot : slots) {
            if (slot.open || !slot.region || slot.region.use_count() != 1) continue;
            release(*slot.region);
            slot = {};
            --active;
            --pending;
        }
    }
    bool overlaps(uint64_t address, uint64_t size) const {
        if (!active || !validSpan(address, size)) return false;
        for (const auto& slot : slots) {
            if (slot.region && intersects(address, size, *slot.region)) return true;
        }
        return false;
    }
    bool permits(uint64_t address, uint64_t size, uint32_t bits) const {
        if (!validSpan(address, size)) return false;
        if (!active) return true;
        for (const auto& slot : slots) {
            if (slot.region && (slot.region->permissions & bits) != bits &&
                intersects(address, size, *slot.region)) return false;
        }
        return true;
    }
    // [lo,hi) is the ordinary mapping that contains q, clipped by transfers.
    void describe(uint64_t q, uint64_t& lo, uint64_t& hi, uint32_t& permissions, uint32_t& attributes) const {
        if (!active) return;
        for (const auto& slot : slots) {
            if (!slot.region) continue;
            const Region& r = *slot.region;
            const auto end = r.address + r.size;
            if (end <= q) lo = std::max(lo, end);
            else if (r.address > q) hi = std::min(hi, r.address);
            else {
                lo = std::max(lo, r.address);
                hi = std::min(hi, end);
                permissions = r.permissions;
                attributes |= 1;  // MemoryAttribute::Locked
            }
        }
    }
private:
    struct Slot { Reference region; uint32_t handle = 0; bool open = false; };
    static bool validSpan(uint64_t address, uint64_t size) {
        return size && size <= std::numeric_limits<uint64_t>::max() - address;
    }
    static bool intersects(uint64_t address, uint64_t size, const Region& region) {
        return address < region.address + region.size && region.address < address + size;
    }
    std::array<Slot,32> slots{};
    uint32_t nextHandle = 0x2a000000;
    size_t active = 0, pending = 0;
};

}
