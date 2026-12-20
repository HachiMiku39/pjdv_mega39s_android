#include "../../tools/eden/pjdv_note_120.h"
#include <cassert>
#include <cmath>
#include <cstring>
#include <iostream>
#include <unordered_map>
#include <vector>

struct FakeMem {
    std::uint64_t base = 0x08004000ULL;
    std::unordered_map<std::uint64_t, std::uint8_t> bytes;

    void write(std::uint64_t addr, const void* src, std::size_t size) {
        const auto* p = static_cast<const std::uint8_t*>(src);
        for (std::size_t i = 0; i < size; ++i) bytes[addr + i] = p[i];
    }

    template <typename T>
    void writeVal(std::uint64_t addr, const T& val) {
        write(addr, &val, sizeof(T));
    }

    static bool read(void* ctx, std::uint64_t addr, void* dst, std::size_t size) {
        auto* self = static_cast<FakeMem*>(ctx);
        auto* out = static_cast<std::uint8_t*>(dst);
        for (std::size_t i = 0; i < size; ++i) {
            auto it = self->bytes.find(addr + i);
            out[i] = (it != self->bytes.end()) ? it->second : 0;
        }
        return true;
    }
};

int main() {
    // 1. Flight math check
    PjdvNotes::Note n{};
    n.duration = 0.8f;
    n.remaining = 0.5f;
    n.amplitude = 20.0f;
    n.frequency = 180.0f;
    n.phase = 30.0f;
    n.center[0] = 100.0f;
    n.center[1] = 200.0f;
    n.velocity[0] = 400.0f;
    n.velocity[1] = -300.0f;
    n.waveAxis[0] = 0.6f;
    n.waveAxis[1] = 0.8f;
    n.previousWave[0] = 1.0f;
    n.previousWave[1] = 2.0f;

    float xy0[2]{}, xyHalf[2]{};
    assert(PjdvNotes::positionAt(n, 0.0, xy0));
    assert(xy0[0] == 100.0f && xy0[1] == 200.0f);
    assert(PjdvNotes::positionAt(n, 1.0 / 120.0, xyHalf));
    const float t = static_cast<float>(1.0 / 120.0) / n.duration;
    const float w = std::sin((n.phase + t * n.frequency) * 0.01745329238474369f) * n.amplitude;
    const float expX = (n.center[0] - n.previousWave[0]) + (t * n.velocity[0] + w * n.waveAxis[0]);
    const float expY = (n.center[1] - n.previousWave[1]) + (t * n.velocity[1] + w * n.waveAxis[1]);
    assert(std::fabs(xyHalf[0] - expX) < 1e-5f);
    assert(std::fabs(xyHalf[1] - expY) < 1e-5f);
    assert(!PjdvNotes::positionAt(n, 0.6, xyHalf)); // exceeds remaining & 1/30

    // 2. Signature verification & read-only guest snapshot
    FakeMem mem;
    PjdvNotes::setGuestReader(&FakeMem::read, &mem);
    PjdvNotes::setMainModule(true, mem.base);
    PjdvNotes::Snapshot snap{};
    // Bad signature -> rejected
    assert(!PjdvNotes::sampleFromGuest(1, &snap));
    assert(PjdvNotes::sigStatus.load() == -1);

    // Valid signature + paused -> rejected cleanly
    PjdvNotes::setMainModule(true, mem.base);
    mem.write(mem.base + PjdvNotes::kJp109FlightSigOffset, PjdvNotes::kJp109FlightSig.data(), 16);
    mem.write(mem.base + PjdvNotes::kJp109ConvertSigOffset, PjdvNotes::kJp109ConvertSig.data(), 16);
    const std::uint64_t game = mem.base + PjdvNotes::kJp109GameOffset;
    mem.writeVal<std::uint8_t>(game, 1);
    mem.writeVal<std::uint8_t>(mem.base + PjdvNotes::kJp109PvOffset + 0, 1);
    mem.writeVal<std::uint8_t>(mem.base + PjdvNotes::kJp109PvOffset + 1, 1); // paused!
    mem.writeVal<float>(game + PjdvNotes::kJp109ClockOffset, 12.5f);
    assert(!PjdvNotes::sampleFromGuest(10, &snap));
    assert(PjdvNotes::sigStatus.load() == 1);

    // Unpause + 2 active notes
    mem.writeVal<std::uint8_t>(mem.base + PjdvNotes::kJp109PvOffset + 1, 0);
    const float c2u[2] = {1.5f, 1.5f};
    mem.write(mem.base + PjdvNotes::kJp109ChartToUIOffset, c2u, sizeof(c2u));
    const std::uint64_t n0 = game + PjdvNotes::kJp109ListBaseOffset + 0 * PjdvNotes::kJp109NoteStride;
    const std::uint64_t n1 = game + PjdvNotes::kJp109ListBaseOffset + 3 * PjdvNotes::kJp109NoteStride;
    mem.writeVal<std::uint64_t>(game + PjdvNotes::kJp109ListHeadOffset, n0);
    mem.writeVal<std::uint64_t>(n0 + 0x08, n1);
    mem.writeVal<std::uint32_t>(n0 + 0x14, 1); // A
    mem.writeVal<float>(n0 + 0x18, 0.42f);
    const float timing0[4] = {0.8f, 10.0f, 90.0f, 15.0f};
    mem.write(n0 + 0x20, timing0, sizeof(timing0));
    mem.writeVal<std::uint32_t>(n0 + 0x70, 101u);
    mem.writeVal<std::uint32_t>(n0 + 0x74, 202u);
    mem.writeVal<float>(n0 + 0x88, 320.0f);
    mem.writeVal<float>(n0 + 0x8c, 180.0f);
    mem.writeVal<std::uint32_t>(n0 + 0x4c0, 77u);
    mem.writeVal<std::uint64_t>(n1 + 0x08, 0);
    mem.writeVal<std::uint32_t>(n1 + 0x14, 3); // Y
    mem.writeVal<float>(n1 + 0x18, 0.75f);
    mem.writeVal<float>(n1 + 0x20, 0.9f);
    mem.writeVal<std::uint32_t>(n1 + 0x74, 303u);

    assert(PjdvNotes::sampleFromGuest(11, &snap));
    assert(snap.count == 2);
    assert(snap.notes[0].slot == 0 && snap.notes[0].kind == 1 && snap.notes[0].buttonAET == 202u);
    assert(snap.notes[0].center[0] == 320.0f && snap.notes[0].center[1] == 180.0f);
    assert(snap.notes[0].sequence == 77u);
    assert(snap.notes[1].slot == 3 && snap.notes[1].kind == 3 && snap.notes[1].buttonAET == 303u);

    // Cycle detection -> rejected
    mem.writeVal<std::uint64_t>(n1 + 0x08, n0);
    assert(!PjdvNotes::sampleFromGuest(12, &snap));

    // Rewind clock detection -> rejected
    mem.writeVal<std::uint64_t>(n1 + 0x08, 0);
    mem.writeVal<float>(game + PjdvNotes::kJp109ClockOffset, 5.0f);
    assert(!PjdvNotes::sampleFromGuest(13, &snap));

    // 3. Real Xiaomi 15 Ultra Ghost Rule EXTREME captured frame regression (note_probe.log)
    PjdvNotes::Snapshot real{};
    real.songSeconds = 12.3645;
    real.chartToUI[0] = 2.6667f;
    real.chartToUI[1] = 2.6471f;
    real.count = 3;
    real.notes[0] = {1, 19, 5, 636, 637, 0.2221f, 1.1545f, 9.0f, 0.0f, 0.0f,
                     {0, 0}, {442.42f, 111.37f}, {-10.47f, -299.82f}, {0, 0}, {0, 0}, 0, 0, 0};
    real.notes[1] = {2, 20, 6, 642, 643, 0.6510f, 1.1505f, 9.0f, 0.0f, 0.0f,
                     {0, 0}, {371.19f, 223.41f}, {-26.15f, -298.86f}, {0, 0}, {0, 0}, 0, 0, 0};
    real.notes[2] = {0, 21, 7, 649, 650, 1.0779f, 1.1439f, 9.0f, 0.0f, 0.0f,
                     {0, 0}, {324.18f, 334.39f}, {-41.75f, -297.08f}, {0, 0}, {0, 0}, 0, 0, 0};

    float d[2]{}, err = 0.0f;
    // n=4 BUTTON_SDW_ABTN
    const float x4[4] = {1137.799f, 1137.799f, 1221.799f, 1221.799f};
    const float y4[4] = {252.813f, 336.813f, 252.813f, 336.813f};
    const float u4[4] = {0.6387f, 0.6387f, 0.7617f, 0.7617f};
    const float v4[4] = {0.7383f, 0.4922f, 0.7383f, 0.4922f};
    assert(PjdvNotes::resolveQuad(real, x4, y4, u4, v4, 1.0 / 120.0, d, &err));
    std::cout << "n=4 SDW_A matched err=" << err << " delta=(" << d[0] << "," << d[1] << ")\n";
    assert(err < 0.1f && d[1] < -4.0f);

    // n=18 BUTTON_ABTN
    const float x18[4] = {1149.799f, 1149.799f, 1213.799f, 1213.799f};
    const float y18[4] = {264.813f, 330.146f, 264.813f, 330.146f};
    const float u18[4] = {0.8838f, 0.8838f, 0.9307f, 0.9307f};
    const float v18[4] = {0.4482f, 0.4004f, 0.4482f, 0.4004f};
    assert(PjdvNotes::resolveQuad(real, x18, y18, u18, v18, 1.0 / 120.0, d, &err));
    std::cout << "n=18 FACE_A matched err=" << err << " delta=(" << d[0] << "," << d[1] << ")\n";
    assert(err < 0.1f && d[1] < -4.0f);

    // n=19 BUTTON_BBTN
    const float x19[4] = {962.512f, 962.512f, 1019.845f, 1019.845f};
    const float y19[4] = {564.042f, 624.042f, 564.042f, 624.042f};
    const float u19[4] = {0.7363f, 0.7363f, 0.8203f, 0.8203f};
    const float v19[4] = {0.1670f, 0.1230f, 0.1670f, 0.1230f};
    assert(PjdvNotes::resolveQuad(real, x19, y19, u19, v19, 1.0 / 120.0, d, &err));
    std::cout << "n=19 FACE_B matched err=" << err << " delta=(" << d[0] << "," << d[1] << ")\n";
    assert(err < 0.1f && d[1] < -4.0f);

    // n=5 BUTTON_SDW_YBTN
    const float x5[4] = {822.487f, 822.487f, 906.487f, 906.487f};
    const float y5[4] = {843.138f, 927.138f, 843.138f, 927.138f};
    const float u5[4] = {0.9229f, 0.9229f, 0.9844f, 0.9844f};
    const float v5[4] = {0.1855f, 0.0625f, 0.1855f, 0.0625f};
    assert(PjdvNotes::resolveQuad(real, x5, y5, u5, v5, 1.0 / 120.0, d, &err));
    std::cout << "n=5 SDW_Y matched err=" << err << " delta=(" << d[0] << "," << d[1] << ")\n";
    assert(err < 0.1f && d[1] < -4.0f);

    // n=6 static target ring -> must NOT match
    const float x6[4] = {1112.0f, 1112.0f, 1192.0f, 1192.0f};
    const float y6[4] = {102.941f, 182.941f, 102.941f, 182.941f};
    const float u6[4] = {0.9404f, 0.9404f, 0.9990f, 0.9990f};
    const float v6[4] = {0.9990f, 0.9404f, 0.9990f, 0.9404f};
    assert(!PjdvNotes::resolveQuad(real, x6, y6, u6, v6, 1.0 / 120.0, d, &err));

    // 4. Real flying ribbon tail regression (note_probe.log n=1, n=2, n=3)
    assert(PjdvNotes::resolveRibbonHead(real, 1190.459f, 294.444f, 1169.139f, 295.183f, 1.0 / 120.0, d, &err));
    std::cout << "n=1 RIBBON_A matched err=" << err << " delta=(" << d[0] << "," << d[1] << ")\n";
    assert(err < 0.1f && d[1] < -4.0f);
    assert(PjdvNotes::resolveRibbonHead(real, 1000.471f, 590.452f, 979.219f, 592.298f, 1.0 / 120.0, d, &err));
    std::cout << "n=2 RIBBON_B matched err=" << err << " delta=(" << d[0] << "," << d[1] << ")\n";
    assert(err < 0.1f && d[1] < -4.0f);
    assert(PjdvNotes::resolveRibbonHead(real, 875.050f, 883.664f, 853.925f, 886.612f, 1.0 / 120.0, d, &err));
    std::cout << "n=3 RIBBON_Y matched err=" << err << " delta=(" << d[0] << "," << d[1] << ")\n";
    assert(err < 0.1f && d[1] < -4.0f);

    std::cout << "notes120 unit tests passed!\n";
    return 0;
}
