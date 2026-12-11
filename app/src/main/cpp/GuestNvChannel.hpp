#pragma once

#include "GuestEvents.hpp"
#include "GuestFsStorage.hpp"
#include "GuestLogPacket.hpp"
#include <array>
#include <cstdint>
#include <cstring>
#include <memory>
#include <algorithm>
#include <functional>
#include <vector>

namespace pjdv {

// Each open gpu channel has its own FIFO allocation, notifier, and syncpoint.
// Unimplemented pushbuffer submissions stop the guest before any fence advances.
class GuestNvChannel {
public:
    explicit GuestNvChannel(uint32_t syncpoint) : syncpointId(syncpoint) {}
    GuestEvents::Event event(uint32_t id) {
        if (id<1 || id>3) return {};
        auto& e=events[id-1];
        if (!e) e=GuestEvents::create(false);
        return e;
    }
    void reportFault() {
        if (errorNotifier && events[2]) GuestEvents::signal(events[2]);
    }
    bool call(uint32_t op,void* guest,GuestLogReader read,GuestFsWriter writer,GuestFsBuffer in,
              GuestFsBuffer out,const std::function<bool(uint32_t)>& validMapFd,uint32_t& result) {
        const size_t bytes=(op>>16)&0x3fff;
        if (!bytes || bytes>32) return false;
        std::array<uint8_t,32> data{};
        result=4;
        if ((op>>30 & 1u) && (in.capacity<bytes || !read || !read(guest,in.address,data.data(),bytes))) return true;
        if ((op>>30 & 2u) && (out.capacity<bytes || !writer.canWrite || !writer.write ||
                               !writer.canWrite(guest,out.address,bytes))) return true;
        const auto u32=[&](size_t at){uint32_t n;std::memcpy(&n,data.data()+at,4);return n;};
        const auto put=[&](size_t at,uint32_t n){std::memcpy(data.data()+at,&n,4);};
        switch(op) {
        case 0x40044801: // SetNvmapFd
            if (!validMapFd || !validMapFd(u32(0))) return true;
            nvmapFd=u32(0);break;
        case 0x40044803: timeoutMs=u32(0); break;
        case 0x4004480d:
            if (u32(0)!=50 && u32(0)!=100 && u32(0)!=150) return true;
            priority=u32(0); break;
        case 0xc018480c: // SetErrorNotifier uses the per-channel notification object on Switch.
            if (u32(0) || u32(4) || u32(8) || u32(12) || u32(16)>1 || u32(20)) return true;
            if (!writer.write(guest,out.address,data.data(),bytes)) return true;
            errorNotifier=u32(16)!=0; break;
        case 0xc020481a: { // Allocate GPFIFO Ex2, initial fence is the completed value.
            const uint32_t count=u32(0);
            if (!nvmapFd || !fifo.empty() || !count || count>65536 || (count & (count-1)) ||
                u32(4)>1024 || u32(8)>1 || u32(20) || u32(24) || u32(28)) return true;
            std::vector<uint64_t> ring(count);
            put(12,syncpointId); put(16,completed);
            if (!writer.write(guest,out.address,data.data(),bytes)) return true;
            fifo=std::move(ring); break;
        }
        case 0xc0104809: { // Allocate object context for this bound channel.
            const uint32_t cls=u32(0);
            if (fifo.empty() || u32(4)) return true;
            if (cls!=0xb197 && cls!=0xb1c0 && cls!=0xb0b5 && cls!=0x902d && cls!=0xa140) return false;
            for (const auto& c:classes) if (c==cls) {result=13;return true;}
            auto slot=std::find(classes.begin(),classes.end(),0);
            if (slot==classes.end()) {result=6;return true;}
            put(8,uint32_t(std::distance(classes.begin(),slot)+1));put(12,0);
            if (!writer.write(guest,out.address,data.data(),bytes)) return true;
            *slot=cls; break;
        }
        case 0x40084714: std::memcpy(&userTag,data.data(),8);break;
        default: return false;
        }
        result=0;return true;
    }
    bool hasFifo() const {return !fifo.empty();}
    uint32_t fenceId() const {return syncpointId;}
    uint32_t fenceValue() const {return completed;}
private:
    uint32_t syncpointId,completed=0,nvmapFd=0,timeoutMs=0,priority=100;
    uint64_t userTag=0;
    bool errorNotifier=false;
    std::array<GuestEvents::Event,3> events{};
    std::array<uint32_t,5> classes{};
    std::vector<uint64_t> fifo;
};
}
