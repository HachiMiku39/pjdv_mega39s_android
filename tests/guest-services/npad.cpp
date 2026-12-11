#include "../../app/src/main/cpp/GuestNpad.hpp"
#include <array>
#include <cassert>
#include <vector>

static uint64_t read64(const uint8_t* p) { uint64_t v; std::memcpy(&v,p,8); return v; }
static uint32_t read32(const uint8_t* p) { uint32_t v; std::memcpy(&v,p,4); return v; }
static const uint8_t* latest(const uint8_t* ring,size_t stride) {
    assert(read64(ring+8)==17 && read64(ring+24)>0 && read64(ring+24)<=16);
    return ring+32+(read64(ring+16)%17)*stride;
}
int main() {
    using N=pjdv::GuestNpad;
    std::vector<uint8_t> shared(N::sharedBytes);
    assert(!N::update(shared.data(),9,0,1,1));
    const uint8_t* player=shared.data()+0x9a00;
    const uint8_t* full=player+0x28;
    for (uint64_t i=0;i<41;++i) {
        const uint64_t keys=(i%2)?0x5001:0;
        assert(N::update(shared.data(),shared.size(),keys,1|2,0x101));
        const auto* p=latest(full,0x30);
        assert(read32(player)==1 && read32(player+0x4188)==1);
        assert(read64(p)==i+1 && read64(p+8)==i+1 && read64(p+16)==keys && read32(p+0x28)==1);
        // Read order and publication match HidCommonLifoHeader, including wraparound.
        for (uint64_t k=0;k<read64(full+24);++k) {
            auto* entry=full+32+((read64(full+16)+17-k)%17)*0x30;
            assert(read64(entry+8)==i+1-k);
        }
        assert(read32(player+8*0x5000)==0);
        assert(read64(latest(player+0x378,0x30)+16)==0);
    }
    assert(N::update(shared.data(),shared.size(),2,2,0x100));
    const auto* portable=player+8*0x5000;
    assert(read32(player)==0 && !read32(latest(full,0x30)+0x28));
    assert(read32(portable)==2 && read64(latest(portable+0x378,0x30)+16)==2);
    assert(N::update(shared.data(),shared.size(),0x8000,4,1));
    assert(read32(player)==4 && read32(portable)==0 && read64(latest(player+0x6c8,0x30)+16)==0x8000);
    const uint8_t* ring=shared.data()+0x400;
    const int32_t touch[]={3,17,19,9,1250,680};
    const int32_t moved[]={9,1279,719};
    const int32_t invalid[]={3,0,0,3,4,5};
    assert(!N::updateTouch(shared.data(),shared.size(),invalid,2,20));
    assert(!read64(ring+24));
    assert(N::updateTouch(shared.data(),shared.size(),touch,2,20));
    auto* sample=latest(ring,0x298);
    assert(read32(sample+16)==2 && read32(sample+32)==1 && read32(sample+36)==3);
    assert(read32(sample+40)==17 && read32(sample+44)==19);
    assert(N::updateTouch(shared.data(),shared.size(),moved,1,8'000'000));
    sample=latest(ring,0x298);
    // Touch deltas use nanoseconds, even though system counter ticks run at 19.2 MHz.
    assert(read64(sample+24)==8'000'000 && read64(sample+64)==8'000'000);
    assert(read32(sample+16)==2 && read32(sample+32)==0 && read32(sample+36)==9);
    assert(read32(sample+72)==2 && read32(sample+76)==3);
    assert(N::updateTouch(shared.data(),shared.size(),nullptr,0,40));
    sample=latest(ring,0x298); assert(read32(sample+16)==1 && read32(sample+32)==2 && read32(sample+36)==9);
    assert(N::updateTouch(shared.data(),shared.size(),nullptr,0,40));
    sample=latest(ring,0x298); assert(!read32(sample+16));
}
