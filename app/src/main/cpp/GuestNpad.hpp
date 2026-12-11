#pragma once
#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <cstring>

namespace pjdv {

// Wire offsets from switchbrew's HID SharedMemoryFormat and the public libnx
// HidNpadCommonLifo / HidTouchScreenLifo. The CPU scheduler writes these only
// between guest slices, while the guest's entire shared mapping is read-only.
class GuestNpad {
    static constexpr size_t ringEntries=17, headerBytes=0x20;
    static uint64_t read(const uint8_t* p) { uint64_t v; std::memcpy(&v,p,sizeof(v)); return v; }
    static uint32_t u32(const uint8_t* p) { uint32_t v; std::memcpy(&v,p,sizeof(v)); return v; }
    template<class T> static void put(uint8_t* p,T v) { std::memcpy(p,&v,sizeof(v)); }
    struct Ring {
        uint8_t *base,*recent,*next;
        uint64_t tail,count,sequence;
        Ring(uint8_t* p,size_t stride) : base(p) {
            const uint64_t old=read(p+16)%ringEntries;
            recent=p+headerBytes+old*stride;
            count=std::min<uint64_t>(read(p+24),16);
            tail=(old+1)%ringEntries;
            sequence=count?read(recent+8)+1:1;
            next=p+headerBytes+tail*stride;
            std::memset(next,0,stride);
            put(next,sequence); put(next+8,sequence);
        }
        void publish() {
            put(base+8,uint64_t(ringEntries)); put(base+16,tail);
            put(base+24,std::min<uint64_t>(count+1,16));
        }
    };
public:
    static constexpr size_t sharedBytes=0x40000;
    static constexpr uint32_t fullKey=1, handheld=2, joyDual=4;

    static bool update(uint8_t* shared,size_t len,uint64_t buttons,uint32_t styles,uint16_t slots) {
        if (!shared || len<sharedBytes) return false;
        // Publish exactly one logical controller. Prefer player one when the
        // title permits FullKey; otherwise use its supported handheld/dual slot.
        size_t active=10, player=0;
        while (player<8 && !(slots&(1u<<player))) ++player;
        uint32_t style=0;
        if (player<8 && (styles&fullKey)) { active=player; style=fullKey; }
        else if ((slots&0x100) && (styles&handheld)) { active=8; style=handheld; }
        else if (player<8 && (styles&joyDual)) { active=player; style=joyDual; }
        for (size_t id=0;id<10;++id) {
            auto* slot=shared+0x9a00+id*0x5000;
            const auto connected=(id==active)?style:0u;
            if (!connected && !u32(slot)) continue;
            // The guest can query a different style than the active one; its
            // disconnected history must still carry monotonic sampling numbers.
            put(slot,connected);
            put(slot+0x4188,connected==fullKey?1u:connected==handheld?12u:connected==joyDual?48u:0u);
            put(slot+0x4190,connected ? uint64_t(0xf800) : 0ull);
            const size_t selected=connected==fullKey?0:connected==handheld?1:2;
            for (size_t i=0;i<7;++i) {
                Ring ring(slot+0x28+i*0x350,0x30);
                if (connected && (i==selected || i==6)) {
                    put(ring.next+16,buttons);
                    put(ring.next+0x28,connected==fullKey?1u:connected==handheld?0x3fu:0x15u);
                }
                ring.publish();
            }
        }
        return true;
    }

    static bool updateTouch(uint8_t* shared,size_t len,const int32_t* triples,size_t count,uint64_t elapsedNs) {
        if (!shared || len<sharedBytes || count>16 || (count && !triples)) return false;
        uint32_t ids=0;
        for (size_t i=0;i<count;++i) {
            const int32_t id=triples[3*i],x=triples[3*i+1],y=triples[3*i+2];
            if (id<0 || id>=32 || (ids & (1u<<id)) || x<0 || x>=1280 || y<0 || y>=720) return false;
            ids|=1u<<id;
        }
        Ring ring(shared+0x400,0x298);
        uint32_t previousIds=0;
        const uint32_t lastCount=ring.count ? std::min(u32(ring.recent+16),16u) : 0;
        for (uint32_t i=0;i<lastCount;++i) {
            auto* p=ring.recent+24+i*0x28;
            uint32_t id=u32(p+12);
            if (id<32 && !(u32(p+8)&2)) previousIds|=1u<<id;
        }
        for (size_t i=0;i<count;++i) {
            uint32_t id=uint32_t(triples[3*i]);
            auto* p=ring.next+24+i*0x28;
            put(p,elapsedNs); put(p+8,(previousIds & (1u<<id))?0u:1u); put(p+12,id);
            put(p+16,uint32_t(triples[3*i+1])); put(p+20,uint32_t(triples[3*i+2]));
        }
        // Keep the release position for one sample; never repeat an End entry.
        for (uint32_t i=0;i<lastCount && count<16;++i) {
            auto* old=ring.recent+24+i*0x28;
            uint32_t id=u32(old+12);
            if (id>=32 || (ids&(1u<<id)) || (u32(old+8)&2)) continue;
            auto* p=ring.next+24+(count++)*0x28;
            std::memcpy(p,old,0x28); put(p,elapsedNs); put(p+8,2u);
        }
        put(ring.next+16,uint32_t(count));
        ring.publish();
        return true;
    }
};
} // namespace pjdv
