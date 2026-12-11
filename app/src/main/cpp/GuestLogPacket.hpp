#pragma once
#include <array>
#include <cstddef>
#include <cstdint>

namespace pjdv {
using GuestLogReader = bool (*)(void* guest, uint64_t address, uint8_t* dst, size_t size);

struct GuestLogBuffer {
    uint64_t address = 0;
    uint64_t size = 0;
};

// A type-0x21 input buffer has a send-static (X) and a send-buffer (A)
// descriptor, of which exactly one contains the packet. Support the equivalent
// explicit X/A forms too. All pointers are interpreted by the guest reader.
inline bool readLogPacket(GuestLogBuffer packet, void* guest, GuestLogReader read) {
    constexpr uint64_t maxPacket = 64 * 1024;
    constexpr size_t headerSize = 24;
    if (!read || !packet.address || packet.size < headerSize || packet.size > maxPacket ||
        packet.address > UINT64_MAX - packet.size) return false;
    // LogPacketHeader: two guest IDs, flags, reserved, severity, verbosity,
    // and the little-endian payload length. Never use a guest ID as a host ID.
    std::array<uint8_t,256> scratch{};
    if (!read(guest, packet.address, scratch.data(), headerSize)) return false;
    const uint32_t payload = uint32_t(scratch[20]) | uint32_t(scratch[21]) << 8 |
                             uint32_t(scratch[22]) << 16 | uint32_t(scratch[23]) << 24;
    if (payload != packet.size - headerSize || (scratch[16] & ~7u) || scratch[18] > 4 ||
        !(scratch[16] & 4)) return false;
    // Continuation packets can split a text chunk. Read and discard their
    // contents, verifying the complete guest range even across a page boundary.
    for (uint64_t cursor = headerSize; cursor < packet.size;) {
        size_t n = packet.size - cursor;
        if (n > scratch.size()) n = scratch.size();
        if (!read(guest, packet.address + cursor, scratch.data(), n)) return false;
        cursor += n;
    }
    return true;
}
} // namespace pjdv
