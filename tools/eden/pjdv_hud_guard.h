#pragma once
#include <cstddef>
#include <cstdint>
#include <span>

namespace PjdvHud {
// ExtraNote may animate notes, but cannot change the difficulty plate, life bar
// or progress rail. Compare to this exact main frame, never to a fixed colour.
constexpr unsigned width = 48;
constexpr unsigned strips = 3;
constexpr unsigned bytes = width * strips * 4;
constexpr unsigned offsets[3][2]{{143, 26}, {310, 65}, {323, 976}};
inline bool consistent(std::span<const std::uint8_t> samples) {
    if (samples.size() < bytes * 2) return false;
    unsigned mismatches = 0;
    for (unsigned i = 0; i < strips; ++i) {
        unsigned delta = 0;
        for (unsigned j = 0; j < width; ++j) {
            const auto off = 4 * (width * i + j);
            for (unsigned k = 0; k < 3; ++k) {
                const int diff = int(samples[off+k]) - int(samples[bytes+off+k]);
                delta += unsigned(diff >= 0 ? diff : -diff);
            }
        }
        if (delta > width * 3 * 32) ++mismatches;
    }
    return mismatches < 2;
}
}
