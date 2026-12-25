#pragma once
#include <cstdint>

namespace PjdvSkin {
// Shader IDs from Eden's program analysis of the two non-NPR skin fragment variants.
// Do not change NPR, the stage, alpha, or postprocessing. Linear light only.
constexpr bool matches(std::uint64_t hash) {
    return hash == 0xc4f1908145b9e87eULL || hash == 0xae24548acae8824dULL;
}
constexpr float gain = 0.78f;
constexpr float shoulder = 1.25f;
// A second, warmer shoulder lifts the shaded cheek under saturated blue stage
// light. It ends at 0.5 in linear RGB. Keep total gain < 3 for monotonicity.
// Neither term introduces light when the scene fades to black.
constexpr float bounceShoulder = 2.f;
constexpr float bounceGain[3]{1.72f, 1.44f, 1.08f};
static_assert(gain + bounceGain[0] < 3.f && gain + bounceGain[1] < 3.f &&
              gain + bounceGain[2] < 3.f);
}
