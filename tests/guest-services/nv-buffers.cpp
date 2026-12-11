#include "../../app/src/main/cpp/GuestAutoBuffers.hpp"
#include "../../app/src/main/cpp/GuestNvFiles.hpp"
#include <cassert>
using namespace pjdv;
static void put(std::array<uint8_t,256>& t,size_t off,uint32_t v) {std::memcpy(t.data()+off,&v,4);}
int main() {
    GuestTransferMemory registry;
    GuestNvFiles nv;
    assert(!nv.open(NvDevice::NvMap) && nv.identify("/dev/nvmap/")==NvDevice::None);
    auto h=registry.create(0x300000,0x800000,0);
    nv.workMemory=registry.retain(h);assert(nv.workMemory);
    assert(registry.close(h));
    auto fd=nv.open(nv.identify("/dev/nvhost-ctrl-gpu"));
    assert(fd && nv.lookup(fd)==NvDevice::CtrlGpu);
    assert(nv.close(fd) && !nv.close(fd) && nv.lookup(fd)==NvDevice::None);
    std::array<uint8_t,256> request{};
    put(request,16,8);put(request,20,0x2000);
    put(request,28,8);put(request,32,0x3000);
    GuestAutoBuffers b;
    assert(b.decode(request,11,8) && b.input.address==0x2000 && b.output.address==0x3000);
    assert(!b.decode(request,10,8));
    put(request,8,8u<<16);put(request,12,0x4000);
    assert(!b.decode(request,11,8));
    put(request,16,0);put(request,20,0);
    put(request,28,0);put(request,32,0);
    put(request,80,8);put(request,84,0x5000);put(request,88,8u<<16);
    assert(b.decode(request,11,8) && b.input.address==0x4000 && b.output.address==0x5000);
    put(request,80,9);
    assert(!b.decode(request,11,8));
    request={};put(request,16,176);put(request,20,0x8000);
    put(request,28,176);put(request,32,0x8000);
    put(request,40,160);put(request,44,0x9000);
    assert(b.decode(request,11,8,2) && b.raw==52 &&
           b.input.capacity==176 && b.output.capacity==176 && b.extraOutput.capacity==160);
    put(request,92,0x10000);
    assert(!b.decode(request,11,8,2));
    request={};put(request,8,24u<<16);put(request,12,0x4000);put(request,16,1);
    put(request,36,16384);put(request,40,0x8000);put(request,48,24);put(request,52,0x4000);
    assert(b.decode(request,11,8,1,2) && b.raw==60 && b.input.address==0x4000 &&
           b.extraInput.address==0x8000 && b.extraInput.capacity==16384 && b.output.capacity==24);
    put(request,16,(8u<<16)|1);put(request,20,0x9000);
    assert(!b.decode(request,11,8,1,2));
    nv.workMemory.reset(); bool released=false;
    registry.collect([&](const auto& r) {released=true;assert(r.size==0x800000);});assert(released);
}
