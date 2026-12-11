#pragma once
#include "GuestFsStorage.hpp"
#include "GuestLogPacket.hpp"
#include "GuestNvFiles.hpp"
#include "GuestNvAddressIoctl.hpp"
#include <algorithm>
#include <array>
#include <chrono>
#include <cstring>
#include <unordered_map>

namespace pjdv {

// These are guest Tegra driver records. Addresses refer only to the guest CPU's
// mappings. The Android Vulkan implementation never receives a guest fd.
class GuestNvIoctl {
public:
    using Backing=GuestNvBacking;
    using BufferRef=std::shared_ptr<const Backing>;
    struct Allocation {
        BufferRef backing;
        uint64_t address=0; uint32_t size=0, alignment=0, references=1;
        uint8_t kind=0; uint32_t flags=0;
        uint64_t pageBytes() const { return (uint64_t(size)+4095)&~uint64_t(4095); }
    };
    const Allocation* allocation(uint32_t handle) const {
        const auto it=objects.find(handle);
        return it==objects.end() || !it->second.references?nullptr:&it->second;
    }
    BufferRef retainBuffer(uint32_t handle,uint64_t offset,uint64_t length) const {
        const auto* a=allocation(handle);
        if (!a || !a->backing || !length || offset>a->backing->size || length>a->backing->size-offset) return {};
        return a->backing;
    }
    bool overlapsPinned(uint64_t lo,uint64_t size) const {
        if (!size || size>UINT64_MAX-lo) return false;
        for (const auto& entry:objects) {
            const auto& a=entry.second;
            if (isPinned(a) && lo<a.address+a.pageBytes() && a.address<lo+size) return true;
        }
        return false;
    }
    void describe(uint64_t q,uint64_t& lo,uint64_t& hi,uint32_t& attributes,uint32_t& deviceRefs) const {
        for (const auto& entry:objects) {
            const auto& a=entry.second;
            if (!isPinned(a)) continue;
            const uint64_t end=a.address+a.pageBytes();
            if (q>=end) lo=std::max(lo,end);
            else if (q<a.address) hi=std::min(hi,a.address);
            else {
                lo=std::max(lo,a.address); hi=std::min(hi,end);
                attributes|=4; // MemoryAttribute::DeviceShared
                ++deviceRefs;
            }
        }
    }
    bool call(NvDevice device,uint32_t fd,uint32_t op,void* guest,GuestLogReader read,GuestFsWriter write,
              GuestFsBuffer input,GuestFsBuffer output,uint32_t& nvResult,GuestFsBuffer extraOutput={},GuestNvFiles* files=nullptr) {
        if (device==NvDevice::AsGpu && files)
            return GuestNvAddressIoctl::call(*files,fd,op,guest,read,write,input,output,extraOutput,
                [this](uint32_t id){ return allocation(id); },nvResult);
        const bool map=device==NvDevice::NvMap && ((op>>8)&255)==1;
        const bool ctrl=device==NvDevice::CtrlGpu && ((op>>8)&255)=='G';
        if (!map && !ctrl) return false;
        if (retired) collectReleased();
        Bytes data{};
        const uint32_t length=(op>>16)&0x3fff;
        const uint32_t direction=op>>30;
        nvResult=4; // BadParameter
        if (!length || length>data.size()) return false;
        if ((direction&2) && (output.capacity<length || !write.canWrite || !write.write ||
            !write.canWrite(guest,output.address,length))) return true;
        size_t extraSize=0;
        if (extraOutput.capacity) {
            if (!ctrl || (op!=0xc0b04705 && op!=0xc0184706)) return false;
            extraSize=op==0xc0b04705 ? 160 : 4;
            if (extraOutput.capacity<extraSize || !write.canWrite || !write.write ||
                !write.canWrite(guest,extraOutput.address,extraSize)) return true;
        }
        if ((direction&1) && (input.capacity<length || !read || !read(guest,input.address,data.data(),length))) return true;
        uint32_t key=0;
        Allocation next{};
        bool erase=false;
        if (map) {
            auto result=mapCommand(op,data,guest,write,key,next,erase);
            if (result==unsupported) return false;
            if (result) { nvResult=result; return true; }
        } else {
            auto result=controlCommand(op,data,extraSize!=0);
            if (result==unsupported) return false;
            if (result) { nvResult=result; return true; }
        }
        if (extraSize && !write.write(guest,extraOutput.address,data.data()+16,extraSize)) return true;
        if ((direction&2) && !write.write(guest,output.address,data.data(),length)) return true;
        if (key) {
            if (erase) objects.erase(key);
            else objects.insert_or_assign(key,next);
            if (!erase && !next.references) ++retired;
            if (op==0xc0080101) nextId+=4;
        }
        nvResult=0;
        return true;
    }

private:
    using Bytes=std::array<uint8_t,176>;
    static constexpr uint32_t unsupported=UINT32_MAX;
    std::unordered_map<uint32_t,Allocation> objects;
    uint32_t nextId=4;
    size_t retired=0;
    static bool isPinned(const Allocation& a) {
        return a.backing && (a.references || a.backing.use_count()>1);
    }
    void collectReleased() {
        for (auto i=objects.begin();i!=objects.end();) {
            if (!i->second.references && !isPinned(i->second)) {
                i=objects.erase(i); --retired;
            } else ++i;
        }
    }
    template<class T> static T get(const Bytes& b,unsigned offset) {
        T x; std::memcpy(&x,b.data()+offset,sizeof(x)); return x;
    }
    template<class T> static void put(Bytes& b,unsigned offset,T x) { std::memcpy(b.data()+offset,&x,sizeof(x)); }

    uint32_t mapCommand(uint32_t op,Bytes& b,void* guest,GuestFsWriter access,uint32_t& key,Allocation& next,bool& erase) {
        const auto first=get<uint32_t>(b,0);
        if (op==0xc0080101) { // Create
            if (!first) return 11;
            if (objects.size()>=8192 || nextId>UINT32_MAX-4) return 6;
            key=nextId; next.size=first; put(b,4,key); return 0;
        }
        const uint32_t handle=op==0xc008010e ? get<uint32_t>(b,4):first;
        const auto* current=allocation(handle);
        switch(op) {
        case 0xc0080103: // FromId
            if (!current || current->references==UINT32_MAX) return 11;
            key=handle; next=*current; ++next.references; put(b,4,handle); return 0;
        case 0xc0200104: { // Alloc: register the application's existing page-aligned backing.
            if (!current) return 11;
            if (current->address) return 6;
            auto align=get<uint32_t>(b,12);
            if (align && (align&(align-1))) return 11;
            align=std::max(align,4096u);
            auto addr=get<uint64_t>(b,24), length=current->pageBytes();
            // GPU allocation alignment need not match the CPU virtual address.
            // The SDK registers individual 4 KiB CPU pages with 128 KiB GPU alignment.
            if (!addr || addr%4096 || length>UINT64_MAX-addr || !access.canWrite ||
                !access.canWrite(guest,addr,length)) return 9;
            key=handle; next=*current; next.address=addr; next.alignment=align; next.kind=b[16];
            next.flags=get<uint32_t>(b,8);
            next.backing=std::make_shared<Backing>(Backing{handle,addr,next.size}); return 0;
        }
        case 0xc0180105: // Free
            if (!handle) return 0;
            if (!current) return 11;
            key=handle;
            erase=current->references==1 && (!current->backing || current->backing.use_count()==1);
            next=*current; --next.references;
            put(b,8,erase?next.address:uint64_t(0));
            put(b,16,erase?uint32_t(next.pageBytes()):0u);
            put(b,20,erase?0u:1u); return 0;
        case 0xc00c0109: { // Param
            if (!current) return 11;
            uint32_t value=0;
            switch(get<uint32_t>(b,4)) {
            case 1: value=current->size; break;
            case 2: value=current->alignment; break;
            case 3: value=uint32_t(-22); break;
            case 4: value=current->address?0x40000000:0; break;
            case 5: value=current->kind; break;
            default: return 11;
            }
            put(b,8,value); return 0;
        }
        case 0xc008010e: // GetId
            if (!current) return 11;
            put(b,0,handle); return 0;
        default: return unsupported;
        }
    }

    // GM20B guest ABI (libnx nvidia/ioctl.h); this is the contract the original
    // game queries, independent of the vendor ID reported by Android Vulkan.
    static uint32_t controlCommand(uint32_t op,Bytes& b,bool separateOutput) {
        switch(op) {
        case 0xc0b04705: { // GetCharacteristics
            // The SDK's Ioctl3 supplies a separate receive buffer and leaves
            // the legacy pointer field zero. Ioctl1 uses the embedded record.
            if (!get<uint64_t>(b,0) || (!separateOutput && !get<uint64_t>(b,8))) return 4;
            put(b,0,uint64_t(160));
            constexpr std::array<uint32_t,40> words{
                0x120,0xb,0xa1,1,0x40000,0,0,0,2,0x20,0x20000,0x20000,
                0x1b,0x30000,1,0x503,0x503,0x80,0x28,0,0x55,0,
                0x902d,0xb197,0xb1c0,0xb06f,0xa140,0xb0b5,
                1,0,2,1,0,1,0x21d70,0,0x30326d67,0x62,0,0};
            std::memcpy(b.data()+16,words.data(),sizeof(words)); return 0;
        }
        case 0x80044701: put(b,0,1u); return 0;
        case 0x80284702: {
            constexpr std::array<uint32_t,10> zcull{32,32,1024,2048,32,32,192,32,64,16};
            std::memcpy(b.data(),zcull.data(),sizeof(zcull)); return 0;
        }
        case 0xc0184706: if (get<uint32_t>(b,0)) put(b,16,3u); return 0;
        case 0x80084714: put(b,0,7u); put(b,4,1u); return 0;
        case 0xc010471c: {
            using namespace std::chrono;
            const auto ns=duration_cast<nanoseconds>(steady_clock::now().time_since_epoch()).count();
            put(b,0,uint64_t(ns)); return 0;
        }
        default: return unsupported;
        }
    }
};

}
