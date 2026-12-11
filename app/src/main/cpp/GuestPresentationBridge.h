#pragma once
#include <cstdint>
#include "GuestDisplayReceipt.h"

// Session and run tokens identify host objects; queue/window/texture values are opaque guest IDs.
// The standalone host CPU regression deliberately leaves this Android-only bridge disconnected.
extern "C" uint64_t pjdvBeginGuestOutput(uint64_t session);
extern "C" void pjdvGuestOutputClear(uint64_t session,uint64_t run,uint64_t window,uint64_t texture,uint32_t index,const float *rgba);
extern "C" void pjdvGuestOutputPresent(uint64_t session, uint64_t run, uint64_t window, uint64_t texture, uint32_t index);
extern "C" void pjdvEndGuestOutput(uint64_t session, uint64_t run);
bool pjdvPresentGuestViOutput(uint64_t session,uint64_t run,uint64_t window,uint64_t texture,
                              uint32_t index,const float* fullClear,GuestDisplayReceipt done);
