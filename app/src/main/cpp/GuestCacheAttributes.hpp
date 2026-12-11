#pragma once
#include <algorithm>
#include <cstdint>
#include <iterator>
#include <map>

namespace pjdv {
// Uncached ranges, stored per guest process; endpoints are validated by the SVC.
// Unicorn CPU and guest-buffer readers already observe the same bytes.
class GuestCacheAttributes {
public:
    bool overlaps(uint64_t lo, uint64_t size) const {
        auto next = ranges.upper_bound(lo);
        return (next != ranges.begin() && std::prev(next)->second > lo) ||
               (next != ranges.end() && next->first - lo < size);
    }
    bool update(uint64_t lo, uint64_t hi, bool uncached) {
        auto first = ranges.lower_bound(lo);
        if (first != ranges.begin()) {
            auto prev = std::prev(first);
            if (prev->second > lo || (uncached && prev->second == lo)) first = prev;
        }
        auto last = uncached ? ranges.upper_bound(hi) : ranges.lower_bound(hi);
        if (first == last) {
            if (!uncached) return true;
            if (ranges.size() == limit) return false;
            ranges.emplace(lo, hi);
            return true;
        }
        const uint64_t left = first->first, right = std::prev(last)->second;
        if (!uncached && left < lo && hi < right && ranges.size() == limit) return false;
        ranges.erase(first, last);
        if (uncached) ranges.emplace(std::min(lo, left), std::max(hi, right));
        else {
            if (left < lo) ranges.emplace(left, lo);
            if (hi < right) ranges.emplace(hi, right);
        }
        return true;
    }
    void describe(uint64_t address, uint64_t& lo, uint64_t& hi, uint32_t& attributes) const {
        auto next = ranges.upper_bound(address);
        if (next != ranges.end()) hi = std::min(hi, next->first);
        if (next == ranges.begin()) return;
        const auto& range = *std::prev(next);
        if (address < range.second) {
            lo = std::max(lo, range.first);
            hi = std::min(hi, range.second);
            attributes |= 8;
        } else lo = std::max(lo, range.second);
    }
private:
    static constexpr std::size_t limit = 8192;
    std::map<uint64_t, uint64_t> ranges;
};
}
