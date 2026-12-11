// Synthetic single-bucket RomFS exercising name collisions, paths and bad offsets.
#include "../../app/src/main/cpp/GuestRomDirectory.hpp"
#include <array>
#include <cassert>
#include <cstdio>

int main() {
    using Dir=pjdv::GuestRomDirectory;
    using Status=Dir::Status;
    std::array<uint8_t,512> b{};
    auto put=[&](size_t off,uint64_t value,size_t n=4){for (size_t i=0;i<n;++i) b[off+i]=uint8_t(value>>(8*i));};
    size_t k=0;
    for (uint64_t field:{80,80,4,84,52,136,4,140,36,256}) { put(k,field,8); k+=8; }
    put(80,24); put(84+16,UINT32_MAX);
    put(108+16,0); put(108+20,1); b[132]='a';
    put(136,0); put(140,24); put(148,8,8); put(156,1,8); put(164,UINT32_MAX); put(168,1); b[172]='x'; b[264]=237;
    char path[]="/tmp/pjdv-romdir-XXXXXX";
    int writer=mkstemp(path);
    assert(writer>=0 && write(writer,b.data(),b.size())==ssize_t(b.size()));
    int reader=open(path,O_RDONLY);
    assert(reader>=0 && unlink(path)==0);
    pjdv::GuestReadOnlyImage image;
    assert(image.attach(reader)); close(reader);
    Dir::Entry e;
    assert(Dir::lookup(image,"/",e)==Status::Found && e.directory);
    assert(Dir::lookup(image,"/a/",e)==Status::Found && e.directory);
    assert(Dir::lookup(image,"/a/x",e)==Status::Found && !e.directory && e.size==1 && e.offset==264);
    uint8_t data; assert(image.read(e.offset,&data,1) && data==237);
    assert(Dir::lookup(image,"/unknown",e)==Status::Missing);
    assert(Dir::lookup(image,"/a/../x",e)==Status::InvalidPath);
    assert(Dir::lookup(image,"a/x",e)==Status::InvalidPath);
    assert(Dir::lookup(image,"/a//x",e)==Status::InvalidPath);
    put(164,0); assert(pwrite(writer,b.data()+164,4,164)==4);
    assert(Dir::lookup(image,"/a/y",e)==Status::Corrupt);
    put(148,UINT64_MAX,8); assert(pwrite(writer,b.data()+148,8,148)==8);
    assert(Dir::lookup(image,"/a/x",e)==Status::Corrupt);
    close(writer);
    std::puts("PASS RomFS root, hash collisions, payload, traversal, cycle, overflow");
}
