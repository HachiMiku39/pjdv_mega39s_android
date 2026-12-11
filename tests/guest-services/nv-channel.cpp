#include "../../app/src/main/cpp/GuestNvChannel.hpp"
#include <cassert>
using namespace pjdv;
using Memory=std::array<uint8_t,4096>;
static bool access(void*,uint64_t a,uint64_t n) {return a<=4096 && n<=4096-a;}
static bool readMem(void* m,uint64_t a,uint8_t* b,size_t n) {
    if (!access(m,a,n)) return false;std::memcpy(b,static_cast<Memory*>(m)->data()+a,n);return true;
}
static bool writeMem(void* m,uint64_t a,const uint8_t* b,size_t n) {
    if (!access(m,a,n)) return false;std::memcpy(static_cast<Memory*>(m)->data()+a,b,n);return true;
}
int main() {
    GuestNvChannel c(21);Memory cpu{};
    auto set=[&](int at,uint32_t n){std::memcpy(cpu.data()+at,&n,4);};
    auto get=[&](int at){uint32_t n;std::memcpy(&n,cpu.data()+at,4);return n;};
    auto call=[&](uint32_t op,uint32_t& result,size_t cap=32) {
        return c.call(op,&cpu,readMem,{access,writeMem},{0,32},{128,cap},[](uint32_t fd){return fd==7;},result);
    };
    uint32_t res=0;
    set(0,3); assert(call(0x40044801,res) && res==4);
    set(0,7); assert(call(0x40044801,res) && res==0);
    set(0,16384); set(4,1);
    assert(call(0xc020481a,res,31) && res==4);
    assert(call(0xc020481a,res) && !res && get(140)==21 && !get(144));
    assert(call(0xc020481a,res) && res==4);
    cpu.fill(0);set(0,0xb197);assert(call(0xc0104809,res) && !res && get(136)!=0);
    assert(call(0xc0104809,res) && res==13);
    cpu.fill(0); set(16,1);auto e=c.event(3);assert(e && !e->load());
    assert(call(0xc018480c,res) && !res);c.reportFault();assert(e->load());
    set(0,100);assert(call(0x4004480d,res) && !res);
    assert(!call(0xc018481b,res) && !c.fenceValue());
}
