#pragma once

#include "GuestFsStorage.hpp"
#include <array>
#include <cstring>

namespace pjdv {

// A small input can be sent in X or A, and each output can use C or B.
// NV ioctl2 has two inputs; ioctl3 has two outputs. Binder has one of each.
struct GuestAutoBuffers {
    GuestFsBuffer input,output,extraInput,extraOutput;
    size_t raw=0;
    static uint32_t word(const std::array<uint8_t,256>& bytes,size_t offset) {
        uint32_t n;std::memcpy(&n,bytes.data()+offset,sizeof(n));return n;
    }
    bool decode(const std::array<uint8_t,256>& bytes,size_t words,size_t scalarBytes,size_t outputs=1,size_t inputs=1) {
        if ((scalarBytes!=8 && scalarBytes!=12) || outputs<1 || outputs>2 || inputs<1 || inputs>2 ||
            words!=(32+scalarBytes+2*outputs+3)/4) return false;
        const size_t firstA=8+8*inputs;
        const size_t firstB=firstA+12*inputs;
        raw=firstB+12*outputs;
        const size_t end=raw+4*words;
        extraInput={};
        extraOutput={};
        for (size_t i=0;i<inputs;i++) {
            const size_t xo=8+8*i,ao=firstA+12*i;
            const uint32_t x=word(bytes,xo);
            const GuestFsBuffer px{word(bytes,xo+4)|(uint64_t((x>>12)&15)<<32)|(uint64_t((x>>6)&63)<<36),x>>16};
            GuestFsBuffer a;
            if ((x&63)!=i || !a.decode(word(bytes,ao),word(bytes,ao+4),word(bytes,ao+8)) ||
                (a.capacity && px.capacity) || (px.capacity && !px.address)) return false;
            (i?extraInput:input)=a.capacity?a:px;
        }
        for (size_t i=0;i<outputs;i++) {
            const size_t bo=firstB+12*i,co=end+8*i;
            const uint32_t c=word(bytes,co+4);
            const GuestFsBuffer pc{word(bytes,co)|(uint64_t(c&65535)<<32),c>>16};
            const uint32_t declared=(word(bytes,end-4)>>(16*i))&65535;
            GuestFsBuffer b;
            if (pc.capacity!=declared || (pc.capacity && !pc.address) ||
                !b.decode(word(bytes,bo),word(bytes,bo+4),word(bytes,bo+8)) || (b.capacity && pc.capacity)) return false;
            (i?extraOutput:output)=b.capacity?b:pc;
        }
        return true;
    }
};
}
