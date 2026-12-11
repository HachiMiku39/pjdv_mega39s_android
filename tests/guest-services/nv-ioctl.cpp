#include "../../app/src/main/cpp/GuestNvIoctl.hpp"
#include <array>
#include <cassert>
#include <cstdio>
#include <cstring>

namespace {
struct Guest {
    std::array<uint8_t,16384> bytes{};
    bool failWrite=false;
    static bool range(void* c,uint64_t address,uint64_t size) {
        auto& ram=static_cast<Guest*>(c)->bytes;
        return address<=ram.size() && size<=ram.size()-address;
    }
    static bool read(void* c,uint64_t address,uint8_t* out,size_t size) {
        if (!range(c,address,size)) return false;
        std::memcpy(out,static_cast<Guest*>(c)->bytes.data()+address,size); return true;
    }
    static bool write(void* c,uint64_t address,const uint8_t* in,size_t size) {
        if (!range(c,address,size) || static_cast<Guest*>(c)->failWrite) return false;
        std::memcpy(static_cast<Guest*>(c)->bytes.data()+address,in,size); return true;
    }
    template<typename T> void in(size_t offset,T v) { std::memcpy(bytes.data()+256+offset,&v,sizeof(v)); }
    template<typename T> T out(size_t offset) { T v; std::memcpy(&v,bytes.data()+512+offset,sizeof(v)); return v; }
};
}

int main() {
    Guest g;
    pjdv::GuestNvIoctl ioctl;
    const auto map=pjdv::NvDevice::NvMap, ctrl=pjdv::NvDevice::CtrlGpu;
    auto call=[&](pjdv::NvDevice device,uint32_t op,uint32_t capacity=176) {
        uint32_t result=~0u;
        bool understood=ioctl.call(device,1,op,&g,Guest::read,{Guest::range,Guest::write},{256,capacity},{512,capacity},result);
        return understood?result:~0u;
    };
    g.in(0,16u);
    assert(call(map,0xc0080101,7)!=0);
    g.failWrite=true; assert(call(map,0xc0080101)!=0); g.failWrite=false;
    assert(!call(map,0xc0080101));
    auto handle=g.out<uint32_t>(4); assert(handle==4);
    g.in(0,handle); g.in(12,131072u); g.in(24,uint64_t(16384));
    assert(call(map,0xc0200104)!=0 && !ioctl.allocation(handle)->address);
    g.in(24,uint64_t(8192)); assert(!call(map,0xc0200104));
    assert(ioctl.allocation(handle)->alignment==131072 && ioctl.allocation(handle)->address==8192);
    assert(ioctl.overlapsPinned(8191,2) && !ioctl.overlapsPinned(12288,1));
    uint64_t lo=0,hi=g.bytes.size(); uint32_t attr=0,refs=0;
    ioctl.describe(8192,lo,hi,attr,refs); assert(lo==8192 && hi==12288 && attr==4 && refs==1);
    g.in(4,handle); assert(!call(map,0xc008010e)); assert(g.out<uint32_t>(0)==handle);
    g.in(0,handle); assert(!call(map,0xc0080103));
    assert(!call(map,0xc0180105) && g.out<uint32_t>(20)==1);
    assert(!call(map,0xc0180105) && g.out<uint64_t>(8)==8192 && !ioctl.allocation(handle));
    g.in(0,4096u); assert(!call(map,0xc0080101)); auto retained=g.out<uint32_t>(4);
    g.in(0,retained); g.in(12,4096u); g.in(24,uint64_t(8192)); assert(!call(map,0xc0200104));
    assert(!ioctl.retainBuffer(retained,4094,3) && !ioctl.retainBuffer(retained,0,0));
    auto slot=ioctl.retainBuffer(retained,4095,1);
    assert(slot && slot->address==8192 && slot->size==4096 && !call(map,0xc0180105));
    assert(!ioctl.allocation(retained) && !ioctl.retainBuffer(retained,0,1) && ioctl.overlapsPinned(8192,4096));
    slot.reset(); assert(!ioctl.overlapsPinned(8192,4096));
    g.in(0,uint64_t(160)); g.in(8,uint64_t(1));
    assert(!call(ctrl,0xc0b04705) && g.out<uint32_t>(16)==0x120 && g.out<uint32_t>(20)==0xb);
    g.in(8,uint64_t(0));
    assert(call(ctrl,0xc0b04705)==4);
    uint32_t nv=99;
    assert(ioctl.call(ctrl,1,0xc0b04705,&g,Guest::read,{Guest::range,Guest::write},{256,176},{512,176},nv,{768,160}) && !nv);
    assert(!std::memcmp(g.bytes.data()+528,g.bytes.data()+768,160));
    g.bytes[512]=77;
    assert(ioctl.call(ctrl,1,0xc0b04705,&g,Guest::read,{Guest::range,Guest::write},{256,176},{512,176},nv,{768,159}) && nv && g.bytes[512]==77);
    assert(g.out<uint64_t>(160)==0x6230326d67ull);
    assert(call(ctrl,0xc0080101)==~0u && call(map,0xc0b04705)==~0u);
    auto sharedIds=std::make_shared<pjdv::GuestNvFiles::Ids>();
    pjdv::GuestNvFiles client(sharedIds),other(sharedIds);
    client.workMemory=std::make_shared<pjdv::GuestTransferMemory::Region>(pjdv::GuestTransferMemory::Region{0x100000,4096,0});
    other.workMemory=client.workMemory;
    auto as=client.open(pjdv::NvDevice::AsGpu), channel=client.open(pjdv::NvDevice::Channel);
    auto foreign=other.open(pjdv::NvDevice::Channel);
    assert(as && channel && foreign && channel!=foreign);
    assert(client.channel(channel)->fenceId()!=other.channel(foreign)->fenceId());
    assert(!client.fenceReached(client.channel(channel)->fenceId(),0));
    auto asCall=[&](uint32_t op) {
        uint32_t value=99;
        assert(ioctl.call(pjdv::NvDevice::AsGpu,as,op,&g,Guest::read,{Guest::range,Guest::write},{256,64},{512,64},value,{},&client));
        return value;
    };
    std::fill_n(g.bytes.begin()+256,64,0);
    g.in(0,1u);
    assert(!asCall(0x40284109));
    g.in(8,48u); assert(!asCall(0xc0404108) && g.out<uint32_t>(24)==4096 && g.out<uint64_t>(16)>0);
    g.in(0,foreign); assert(asCall(0x40044101)!=0);
    g.in(0,channel); assert(!asCall(0x40044101));
    assert(client.addressSpace(channel)==client.addressSpace(as));
    assert(client.close(as) && client.addressSpace(channel) && !client.addressSpace(as));
    puts("Checked real-layout Tegra capabilities, NvMap commit-after-write, backing bounds and reference lifetime.");
}
