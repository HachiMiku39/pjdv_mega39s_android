#pragma once

#include "GuestFsStorage.hpp"
#include "GuestLogPacket.hpp"
#include <cstdint>
#include <functional>

namespace pjdv {

// Decode the user's GM20B pushbuffer in its GPU address space. A decoded method
// is not a completed draw; the consumer explicitly accepts each method.
struct GuestGpuFifo {
    enum class State { Complete, Unmapped, Invalid, Unsupported };
    struct Trace {
        uint32_t entries=0, methods=0, firstUnsupported=UINT32_MAX, unsupportedSubchannel=0;
        State state=State::Invalid;
    };
    using Resolve=std::function<bool(uint64_t,uint64_t,uint64_t&)>;
    using Method=std::function<bool(uint32_t,uint32_t,uint32_t)>;

    static Trace decode(void* guest,GuestLogReader read,GuestFsBuffer entries,uint32_t count,
                        const Resolve& resolve,const Method& method) {
        Trace trace;
        if (!count || count>65536 || !read || !resolve || !method ||
            entries.capacity<uint64_t(count)*8 || entries.address>UINT64_MAX-uint64_t(count)*8) return trace;
        uint32_t remain=0,sub=0,reg=0,mode=0;
        uint64_t totalWords=0;
        for (uint32_t i=0;i<count;i++) {
            uint32_t words[2]{};
            if (!read(guest,entries.address+uint64_t(i)*8,reinterpret_cast<uint8_t*>(words),8)) {
                trace.state=State::Unmapped; return trace;
            }
            ++trace.entries;
            const uint32_t length=(words[1]>>10)&0x1fffff;
            const uint64_t gpuVa=uint64_t(words[0]&~3u)|(uint64_t(words[1]&255)<<32);
            if (!length && !words[0] && !words[1]) continue; // GPFIFO NOP
            if (!length || (words[0]&3) || (words[1]&0x300)) {
                trace.state=State::Unsupported; return trace;
            }
            totalWords+=length;
            if (totalWords>4u*1024*1024) return trace;
            uint64_t cpu=0;
            if (!resolve(gpuVa,uint64_t(length)*4,cpu) || cpu>UINT64_MAX-uint64_t(length)*4) {
                trace.state=State::Unmapped; return trace;
            }
            std::array<uint32_t,128> block;
            for (uint32_t offset=0;offset<length;) {
                const auto n=std::min<size_t>(length-offset,block.size());
                if (!read(guest,cpu+uint64_t(offset)*4,reinterpret_cast<uint8_t*>(block.data()),n*4)) {
                    trace.state=State::Unmapped; return trace;
                }
                offset+=uint32_t(n);
                for (size_t j=0;j<n;j++) {
                    const uint32_t word=block[j];
                    uint32_t data=word;
                    if (!remain) {
                        if (!word) continue; // DMA NOP
                        mode=word>>29; sub=(word>>13)&7; reg=word&0xfff;
                        if (word&0x1000) return trace;
                        if (mode!=1 && mode!=3 && mode!=4 && mode!=5) {
                            trace.state=State::Unsupported; trace.firstUnsupported=reg; trace.unsupportedSubchannel=sub;
                            return trace;
                        }
                        const auto parameter=(word>>16)&0x1fff;
                        if (mode!=4) {remain=parameter;continue;}
                        data=parameter;
                    } else --remain;
                    ++trace.methods;
                    if (!method(sub,reg,data)) {
                        trace.state=State::Unsupported;trace.firstUnsupported=reg;trace.unsupportedSubchannel=sub;return trace;
                    }
                    if (mode==1 || mode==5) ++reg;
                    if (mode==5) mode=3;
                    if (reg>0xfff && remain) return trace;
                }
            }
        }
        trace.state=remain?State::Invalid:State::Complete;
        return trace;
    }
};
}
