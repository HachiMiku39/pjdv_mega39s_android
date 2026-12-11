#pragma once
#include "GuestSpriteGeometry.hpp"
#include "GuestWindowImages.h"
#include <memory>
namespace pjdv {
// One real SDK draw, suitable for the private window-sized pass. The containing game frame
// may have other draws, so this individual draw cannot release a swapchain presentation.
GuestWindowImages::Encode guestSpriteDraw(std::shared_ptr<const GuestSpriteGeometry::Sample> draw);
bool pjdvStageSpriteDraw(uint64_t session, uint64_t run, uint32_t index,
                         std::shared_ptr<const GuestSpriteGeometry::Sample> draw);
} // namespace pjdv
