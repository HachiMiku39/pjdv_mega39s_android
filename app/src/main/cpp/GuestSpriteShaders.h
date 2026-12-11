#pragma once
#include <cstdint>
#include <memory>
#include <vector>

namespace pjdv {
struct SpriteShaders { std::vector<uint32_t> vertex,fragment; std::vector<uint8_t> fragmentConstants; };
std::shared_ptr<const SpriteShaders> guestSpriteShaders(unsigned kind);
}
