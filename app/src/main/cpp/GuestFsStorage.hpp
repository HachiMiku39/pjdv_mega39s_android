#pragma once

#include "GuestReadOnlyImage.hpp"
#include <algorithm>
#include <array>
#include <limits>

namespace pjdv {

struct GuestFsWriter {
    bool (*canWrite)(void*,uint64_t,uint64_t) = nullptr;
    bool (*write)(void*,uint64_t,const uint8_t*,size_t) = nullptr;
};

// A single writable HIPC B buffer (MapAlias); this never supplies a host pointer.
struct GuestFsBuffer {
    uint64_t address = 0, capacity = 0;
    bool decode(uint32_t sizeLo,uint32_t addressLo,uint32_t hi) {
        if ((hi & 3)>1) return false; // Normal or NonSecure transfer.
        address = addressLo | (uint64_t(hi >> 28) << 32) | (uint64_t((hi >> 2) & 0x3fffff) << 36);
        capacity = sizeLo | (uint64_t((hi >> 24) & 15) << 32);
        return (!capacity || address) && capacity <= std::numeric_limits<uint64_t>::max()-address;
    }
};

struct GuestFsStorage {
    static constexpr uint32_t notMounted = 2 | (1002 << 9);
    static constexpr uint32_t outOfRange = 2 | (3005 << 9);
    static constexpr uint32_t invalidOffset = 2 | (6061 << 9);
    static constexpr uint32_t invalidSize = 2 | (6062 << 9);
    static constexpr uint32_t readFailure = 2 | (5305 << 9);
    struct ReadResult { bool valid; uint32_t result; };

    uint64_t requests = 0, bytes = 0;
    ReadResult read(const GuestReadOnlyImage& image,uint64_t offset,uint64_t count,GuestFsBuffer buffer,
                    void* guest,GuestFsWriter out) {
        if (!image.size()) return {true,notMounted};
        if (offset>INT64_MAX) return {true,invalidOffset};
        if (count>INT64_MAX || count>buffer.capacity) return {true,invalidSize};
        if (offset>image.size() || count>image.size()-offset) return {true,outOfRange};
        if (count && (!out.canWrite || !out.write || !out.canWrite(guest,buffer.address,buffer.capacity)))
            return {false,0};
        // Bound resident scratch for large assets and retain the original read-only fd.
        std::array<uint8_t,32768> scratch;
        for (uint64_t copied=0; copied<count;) {
            const size_t n=static_cast<size_t>(std::min<uint64_t>(scratch.size(),count-copied));
            if (!image.read(offset+copied,scratch.data(),n)) return {true,readFailure};
            if (!out.write(guest,buffer.address+copied,scratch.data(),n)) return {false,0};
            copied+=n;
        }
        ++requests;
        bytes+=count;
        return {true,0};
    }
};
} // namespace pjdv
