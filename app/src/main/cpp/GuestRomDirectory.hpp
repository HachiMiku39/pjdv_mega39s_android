#pragma once
#include "GuestReadOnlyImage.hpp"
#include <algorithm>
#include <array>
#include <cstring>
#include <string_view>

namespace pjdv {
// NRO/NSO executables are outside this view. Names refer only to RomFS records,
// never to host paths. Offsets returned for files are absolute in the mounted image.
class GuestRomDirectory {
public:
    struct Entry { bool directory=false; uint64_t offset=0,size=0; };
    enum class Status { Found, Missing, InvalidPath, Corrupt };
    static Status lookup(const GuestReadOnlyImage& image,std::string_view path,Entry& out) {
        out={};
        if (path.empty() || path.size()>0x300 || path.front()!='/') return Status::InvalidPath;
        std::array<uint64_t,10> header{};
        if (!image.read(0,reinterpret_cast<uint8_t*>(header.data()),sizeof(header)) ||
            header[0]!=80 || header[9]<80 || header[9]>image.size()) return Status::Corrupt;
        for (size_t i=1;i<9;i+=2) {
            if (header[i]<80 || header[i]>image.size() || header[i+1]>image.size()-header[i]) return Status::Corrupt;
            for (size_t k=1;k<i;k+=2)
                if (header[i+1] && header[k+1] && header[i]<header[k]+header[k+1] && header[k]<header[i]+header[i+1])
                    return Status::Corrupt;
        }
        if (header[4]<24 || !header[2] || header[2]%4 || !header[6] || header[6]%4) return Status::Corrupt;
        std::array<uint8_t,24> root{};
        if (!image.read(header[3],root.data(),root.size()) || u32(root.data()) || u32(root.data()+20)) return Status::Corrupt;
        uint32_t parent=0;
        path.remove_prefix(1);
        if (path.empty()) { out.directory=true; return Status::Found; }
        while (!path.empty()) {
            const auto slash=path.find('/');
            auto part=path.substr(0,slash);
            if (part.empty() || part.size()>255 || part=="." || part==".." ||
                part.find('\0')!=part.npos || part.find('\\')!=part.npos) return Status::InvalidPath;
            const bool final=slash==path.npos;
            uint32_t at;
            const auto dir=find(image,header,part,parent,true,at,out);
            if (dir==Status::Corrupt) return dir;
            if (final) return dir==Status::Found?dir:find(image,header,part,parent,false,at,out);
            if (dir!=Status::Found) return dir;
            parent=at;
            path.remove_prefix(slash+1);
        }
        return Status::Found; // The final component was a directory with a trailing slash.
    }
private:
    static uint32_t u32(const uint8_t* b) { uint32_t n; std::memcpy(&n,b,4); return n; }
    static uint64_t u64(const uint8_t* b) { uint64_t n; std::memcpy(&n,b,8); return n; }
    static Status find(const GuestReadOnlyImage& image,const std::array<uint64_t,10>& h,
                       std::string_view name,uint32_t parent,bool dir,uint32_t& at,Entry& out) {
        const size_t i=dir?1:5,fixed=dir?24:32;
        uint32_t hash=parent^123456789u;
        for (unsigned char c:name) hash=((hash>>5)|(hash<<27))^c;
        if (!image.read(h[i]+4*(hash%(h[i+1]/4)),reinterpret_cast<uint8_t*>(&at),4)) return Status::Corrupt;
        std::array<uint8_t,32> fields{};
        for (uint64_t steps=0;at!=UINT32_MAX;++steps) {
            if (steps>=std::min<uint64_t>(65536,h[i+3]/fixed) || at%4 || at>h[i+3] || fixed>h[i+3]-at ||
                !image.read(h[i+2]+at,fields.data(),fixed)) return Status::Corrupt;
            const auto len=u32(fields.data()+fixed-4);
            if (len>255 || len>h[i+3]-at-fixed) return Status::Corrupt;
            if (u32(fields.data())==parent && len==name.size()) {
                std::array<uint8_t,255> bytes;
                if (!image.read(h[i+2]+at+fixed,bytes.data(),len)) return Status::Corrupt;
                if (!std::memcmp(bytes.data(),name.data(),len)) {
                    if (dir) { out={true,at,0}; return Status::Found; }
                    const uint64_t off=u64(fields.data()+8),size=u64(fields.data()+16);
                    if (off>image.size()-h[9] || size>image.size()-h[9]-off) return Status::Corrupt;
                    const uint64_t start=h[9]+off;
                    for (size_t k=1;k<9;k+=2) if (size && h[k+1] && start<h[k]+h[k+1] && h[k]<start+size) return Status::Corrupt;
                    out={false,start,size}; return Status::Found;
                }
            }
            at=u32(fields.data()+fixed-8);
        }
        return Status::Missing;
    }
};
}
