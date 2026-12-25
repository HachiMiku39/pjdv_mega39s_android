#include "pjdv_hud_guard.h"
#include "pjdv_skin.h"
#include <algorithm>
#include <array>
#include <cassert>
#include <cmath>
#include <iostream>

int main() {
    using namespace PjdvHud;
    std::array<std::uint8_t, 2 * bytes> pixels{};
    assert(consistent(pixels));
    assert(!consistent(std::span{pixels}.first(2 * bytes - 1)));
    std::fill_n(pixels.begin(), bytes, 224);
    assert(!consistent(pixels));
    std::fill_n(pixels.begin() + bytes, bytes, 218);
    for (unsigned i = 3; i < bytes; i += 4) pixels[i] = 0;
    assert(consistent(pixels)); // alpha is irrelevant
    std::fill_n(pixels.begin() + bytes, width * 4, 15);
    assert(consistent(pixels)); // one band can overlap a moving note
    std::fill_n(pixels.begin() + bytes + width * 4, width * 4, 0);
    assert(!consistent(pixels));
    assert(!PjdvSkin::matches(0x5625c8821c382c02ULL));
    assert(PjdvSkin::matches(0xc4f1908145b9e87eULL));
    assert(PjdvSkin::matches(0xae24548acae8824dULL));
    for (float gain : PjdvSkin::bounceGain) {
        float previous = -1.f;
        for (int i = -256; i <= 8192; ++i) {
            const float x = i / 4096.f;
            const float l = std::clamp(x, 0.f, 1.f);
            const float w = std::clamp(1.f - PjdvSkin::shoulder * l, 0.f, 1.f);
            const float base = x + PjdvSkin::gain * l * w * w;
            const float ramp = std::clamp(1.f - PjdvSkin::bounceShoulder * l, 0.f, 1.f);
            const float y = base + gain * l * ramp * ramp;
            assert(y >= base && y > previous && y <= base + 0.128f);
            if (x <= 0.f || x >= 0.8f) assert(y == x);
            if (x >= 0.5f) assert(y == base);
            if (x > 0.f && x < 1.f) assert(y < 1.f);
            previous = y;
        }
    }
    std::cout << "Replay consistency and bounded skin response passed\n";
}
