#pragma once
#include "GuestGpuAddressSpace.hpp"
#include "GuestFsStorage.hpp"
#include "GuestLogPacket.hpp"
#include "GuestNvFiles.hpp"
#include <array>
#include <cstring>

namespace pjdv {

class GuestNvAddressIoctl {
public:
    template<class Lookup> static bool call(GuestNvFiles& files,uint32_t fd,uint32_t op,
            void* guest,GuestLogReader read,GuestFsWriter writer,GuestFsBuffer input,GuestFsBuffer output,
            GuestFsBuffer extra,Lookup lookup,uint32_t& result) {
        auto vm=files.addressSpace(fd);
        if (!vm) { result=4; return true; }
        const auto length=(op>>16)&0x3fff;
        Bytes b{};
        result=4;
        if (!length || length>b.size()) return false;
        if (input.capacity<length || !read || !read(guest,input.address,b.data(),length)) return true;
        if ((op>>31) && (output.capacity<length || !writer.write || !writer.canWrite ||
                          !writer.canWrite(guest,output.address,length))) return true;
        auto send=[&](){return writer.write(guest,output.address,b.data(),length);};
        switch(op) {
        case 0x40284109: // InitializeEx
            if (get<uint32_t>(b,4)) return false; // Sharing an external AS is a separate operation.
            result=vm->initialize(get<uint32_t>(b,8),get<uint64_t>(b,16),get<uint64_t>(b,32),get<uint64_t>(b,24));
            return true;
        case 0x40044101: // BindChannel
            result=files.bindChannel(fd,get<uint32_t>(b,0))?0:4; return true;
        case 0xc0404108: { // GetVARegions
            std::array<GuestNvFiles::GpuSpace::VaRegion,2> records{};
            static_assert(sizeof(records)==48);
            if (!vm->regions(records)) {result=11; return true;}
            const auto capacity=get<uint32_t>(b,8);
            const size_t n=std::min<size_t>(capacity/sizeof(records[0]),records.size())*sizeof(records[0]);
            if (extra.capacity && (extra.capacity<n || !writer.canWrite(guest,extra.address,n))) return true;
            put(b,8,uint32_t(sizeof(records)));
            std::memcpy(b.data()+16,records.data(),n);
            if (extra.capacity && n && !writer.write(guest,extra.address,b.data()+16,n)) return true;
            if (send()) result=0;
            return true;
        }
        case 0xc0184102: { // AllocSpace
            const auto pages=get<uint32_t>(b,0), pageSize=get<uint32_t>(b,4);
            auto addr=get<uint64_t>(b,16);
            result=vm->reserve(pages,pageSize,get<uint32_t>(b,8),addr);
            if (result) return true;
            put(b,16,addr);
            if (!send()) {vm->freeSpace(addr,pages,pageSize); result=4;}
            return true;
        }
        case 0xc0104103: // FreeSpace
            if (send()) result=vm->freeSpace(get<uint64_t>(b,0),get<uint32_t>(b,8),get<uint32_t>(b,12));
            return true;
        case 0xc0284106: { // MapBufferEx
            const auto* allocation=lookup(get<uint32_t>(b,8));
            if (!allocation || !allocation->backing) { result=11; return true; }
            auto addr=get<uint64_t>(b,32);
            result=vm->map(get<uint32_t>(b,0),get<uint32_t>(b,4),allocation->backing,allocation->alignment,
                get<uint32_t>(b,12),get<uint64_t>(b,16),get<uint64_t>(b,24),addr);
            if (result) return true;
            put(b,32,addr);
            if (!send()) {vm->unmap(addr); result=4;}
            return true;
        }
        case 0xc0084105: // UnmapBuffer
            if (send()) result=vm->unmap(get<uint64_t>(b,0));
            return true;
        default: return false;
        }
    }
private:
    using Bytes=std::array<uint8_t,64>;
    template<class T> static T get(const Bytes& b,unsigned off) {
        T v; std::memcpy(&v,b.data()+off,sizeof(v)); return v;
    }
    template<class T> static void put(Bytes& b,unsigned off,T value) {std::memcpy(b.data()+off,&value,sizeof(value));}
};

}
