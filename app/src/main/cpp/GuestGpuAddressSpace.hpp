#pragma once

#include <algorithm>
#include <array>
#include <cstdint>
#include <iterator>
#include <limits>
#include <map>
#include <memory>
#include <utility>

namespace pjdv {

// One nvhost-as-gpu file description. The owning nvdrv session serializes calls.
// Addresses returned by resolve are guest CPU addresses. No page is owned by this table.
template<class Backing>
class GuestGpuAddressSpace {
public:
    struct VaRegion {
        uint64_t offset;
        uint32_t pageSize;
        uint32_t pad;
        uint64_t pages;
    };
    static_assert(sizeof(VaRegion) == 24, "nvhost VaRegion layout");

    uint32_t initialize(uint32_t bigPage, uint64_t start = 0, uint64_t end = 0,
                        uint64_t split = 0) {
        if (bigPage_) return InvalidState;
        if (!bigPage) bigPage = 0x20000;
        if (bigPage != 0x10000 && bigPage != 0x20000) return BadValue;
        if (!start && !end && !split) {
            start = uint64_t(bigPage) << 10;
            split = uint64_t{1} << 34;
            end = uint64_t{1} << 37;
        }
        if (!start || start >= split || split >= end || end > Limit ||
            start % SmallPage || split % bigPage || end % bigPage) return BadValue;
        regions_ = {{{start, SmallPage, 0, (split - start) / SmallPage},
                     {split, bigPage, 0, (end - split) / bigPage}}};
        bigPage_ = bigPage;
        return Success;
    }

    bool regions(std::array<VaRegion, 2>& out) const {
        if (!bigPage_) return false;
        out = regions_;
        return true;
    }

    uint32_t reserve(uint32_t pages, uint32_t pageSize, uint32_t flags,
                     uint64_t& addressOrAlignment) {
        if (!validPage(pageSize) || !pages) return BadValue;
        if ((flags & ~(Fixed | Sparse)) || ((flags & Sparse) && pageSize == SmallPage))
            return NotImplemented;
        if (reservations_.size() >= MaxEntries) return InsufficientMemory;
        const auto& region = regionFor(pageSize);
        const uint64_t span = uint64_t(pages) * pageSize;
        uint64_t address = addressOrAlignment;
        if (flags & Fixed) {
            if (address % pageSize || !inside(region, address, span) ||
                occupiedUntil(address, address + span) != address) return BadValue;
        } else {
            const uint64_t alignment = address ? address : pageSize;
            if (!powerOfTwo(alignment) || alignment < pageSize || alignment > Limit)
                return BadValue;
            if (!findSpace(region, alignment, span, address)) return InsufficientMemory;
        }
        reservations_.emplace(address, Reservation{span, pageSize});
        addressOrAlignment = address;
        return Success;
    }

    uint32_t freeSpace(uint64_t address, uint32_t pages, uint32_t pageSize) {
        auto r = reservations_.find(address);
        if (r == reservations_.end() || r->second.pageSize != pageSize ||
            r->second.span != uint64_t(pages) * pageSize) return BadValue;
        // Only fixed mappings within this reservation can occupy its interval.
        auto first = mappings_.lower_bound(address);
        auto last = mappings_.lower_bound(address + r->second.span);
        mappings_.erase(first, last);
        reservations_.erase(r);
        return Success;
    }

    uint32_t map(uint32_t flags, uint32_t kind, std::shared_ptr<const Backing> backing,
                 uint32_t backingAlignment, uint32_t pageSize, uint64_t bufferOffset,
                 uint64_t size, uint64_t& address) {
        if (!bigPage_) return InvalidState;
        if (flags & ~(Fixed | Cacheable)) return NotImplemented;
        if (!backing || !backing->handle || !backing->address ||
            !powerOfTwo(backingAlignment) || backingAlignment < SmallPage ||
            backing->address % SmallPage || bufferOffset % SmallPage ||
            (pageSize && !validPage(pageSize)) ||
            (kind > 255 && kind != std::numeric_limits<uint32_t>::max())) return BadValue;
        if (!size) size = backing->size;
        if (!size || bufferOffset >= backing->size || size > backing->size - bufferOffset ||
            backing->address > UINT64_MAX - bufferOffset ||
            size - 1 > UINT64_MAX - (backing->address + bufferOffset)) return BadValue;
        uint64_t pos = address;
        const bool alignedBig = backingAlignment >= bigPage_ && !(bufferOffset % bigPage_);
        if (!pageSize) pageSize = alignedBig ? bigPage_ : SmallPage;
        if (pageSize == bigPage_ && !alignedBig) return BadValue;
        if (flags & Fixed) {
            auto reservation = reservations_.upper_bound(pos);
            if (reservation == reservations_.begin()) return BadValue;
            --reservation;
            pageSize = std::min(pageSize, reservation->second.pageSize);
            if (pos % pageSize || pos - reservation->first >= reservation->second.span)
                return BadValue;
        }
        if (size > Limit) return BadValue;
        const uint64_t span = alignUp(size, pageSize);
        if (flags & Fixed) {
            const auto& r = *std::prev(reservations_.upper_bound(pos));
            if (span > r.second.span - (pos - r.first) ||
                overlapsUntil(mappings_, pos, pos + span) != pos) return BadValue;
        } else if (!findSpace(regionFor(pageSize), pageSize, span, pos)) {
            return InsufficientMemory;
        }
        if (mappings_.size() >= MaxEntries) return InsufficientMemory;
        mappings_.emplace(pos, Mapping{span, size, bufferOffset, kind, std::move(backing)});
        address = pos;
        return Success;
    }

    uint32_t unmap(uint64_t address) {
        return mappings_.erase(address) ? Success : BadValue;
    }

    bool resolve(uint64_t gpuAddress, uint64_t bytes, uint64_t& guestCpuAddress) const {
        if (!bytes || gpuAddress >= Limit || bytes > Limit - gpuAddress) return false;
        auto it = mappings_.upper_bound(gpuAddress);
        if (it == mappings_.begin()) return false;
        --it;
        const auto& first = it->second;
        const uint64_t delta = gpuAddress - it->first;
        if (delta >= first.bytes) return false;
        // Adjacent VA mappings may only form a single CPU view when they also
        // describe adjacent bytes in the same retained allocation.
        uint64_t available = first.bytes - delta;
        const uint64_t offset = first.bufferOffset + delta;
        while (bytes > available) {
            if (++it == mappings_.end() || it->first != gpuAddress + available ||
                it->second.backing != first.backing ||
                it->second.bufferOffset != offset + available) return false;
            available += it->second.bytes;
        }
        guestCpuAddress = first.backing->address + offset;
        return true;
    }

private:
    static constexpr uint32_t Success = 0, NotImplemented = 1, InsufficientMemory = 6,
                              InvalidState = 8, BadValue = 11;
    static constexpr uint32_t Fixed = 1, Sparse = 2, Cacheable = 4;
    static constexpr uint32_t SmallPage = 4096;
    static constexpr uint64_t Limit = uint64_t{1} << 40;
    static constexpr size_t MaxEntries = 16384;
    struct Reservation { uint64_t span; uint32_t pageSize; };
    struct Mapping {
        uint64_t span, bytes, bufferOffset;
        uint32_t kind;
        std::shared_ptr<const Backing> backing;
    };
    uint32_t bigPage_ = 0;
    std::array<VaRegion, 2> regions_{};
    std::map<uint64_t, Reservation> reservations_;
    std::map<uint64_t, Mapping> mappings_;

    bool validPage(uint32_t page) const { return bigPage_ && (page == SmallPage || page == bigPage_); }
    const VaRegion& regionFor(uint32_t page) const { return regions_[page == SmallPage ? 0 : 1]; }
    static bool powerOfTwo(uint64_t n) { return n && !(n & (n - 1)); }
    static uint64_t alignUp(uint64_t v, uint64_t alignment) {
        return (v + alignment - 1) & ~(alignment - 1);
    }
    static bool inside(const VaRegion& r, uint64_t pos, uint64_t bytes) {
        const uint64_t end = r.offset + r.pages * r.pageSize;
        return pos >= r.offset && pos < end && bytes <= end - pos;
    }

    template<class Table>
    static uint64_t overlapsUntil(const Table& t, uint64_t pos, uint64_t end) {
        auto it = t.upper_bound(pos);
        if (it != t.begin()) {
            const auto& previous = *std::prev(it);
            const uint64_t previousEnd = previous.first + previous.second.span;
            if (previousEnd > pos) return previousEnd;
        }
        if (it != t.end() && it->first < end) return it->first + it->second.span;
        return pos;
    }
    uint64_t occupiedUntil(uint64_t pos, uint64_t end) const {
        return std::max(overlapsUntil(reservations_, pos, end), overlapsUntil(mappings_, pos, end));
    }
    bool findSpace(const VaRegion& r, uint64_t alignment, uint64_t span, uint64_t& pos) const {
        pos = alignUp(r.offset, alignment);
        while (inside(r, pos, span)) {
            const uint64_t after = occupiedUntil(pos, pos + span);
            if (after == pos) return true;
            pos = alignUp(after, alignment);
        }
        return false;
    }
};

} // namespace pjdv
