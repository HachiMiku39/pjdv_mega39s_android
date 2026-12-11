#include "../../app/src/main/cpp/GuestThreads.hpp"
#include <cassert>

int main() {
    using Threads=pjdv::GuestThreads;
    uc_engine* cpu=nullptr;
    assert(uc_open(UC_ARCH_ARM64,UC_MODE_ARM,&cpu)==UC_ERR_OK);
    assert(uc_mem_map(cpu,0x10000,4096,UC_PROT_ALL)==UC_ERR_OK);
    uint32_t add=0x91000400; // add x0,x0,#1
    assert(uc_mem_write(cpu,0x10000,&add,4)==UC_ERR_OK);
    Threads t;
    pjdv::GuestEvents events;
    assert(t.initialize(cpu,0x10000,0x20000,0x31000,44,0));
    auto reg=[&](int id) { uint64_t v=0; assert(uc_reg_read(cpu,id,&v)==UC_ERR_OK); return v; };
    assert(t.choose()==0 && t.resume(cpu,0));
    assert(reg(UC_ARM64_REG_X1)==0x100 && reg(UC_ARM64_REG_TPIDRRO_EL0)==0x31000);
    uint64_t preserved=292;
    assert(uc_reg_write(cpu,UC_ARM64_REG_X5,&preserved)==UC_ERR_OK);
    assert(uc_emu_start(cpu,0x10000,0x10004,0,0)==UC_ERR_OK && t.save(cpu));
    uint32_t child=t.create(cpu,0x10000,99,0x30000,0x32000,36,1);
    assert(child==0x101 && t.runnable()==1 && t.start(child) && !t.start(child));
    auto focus=pjdv::GuestEvents::create();
    uint32_t wait[]={events.copyReadable(focus),child};
    t.waitCurrent(wait,2,-1,events);
    assert(t.choose()==1 && t.resume(cpu,1));
    assert(reg(UC_ARM64_REG_PC)==0x10000 && reg(UC_ARM64_REG_X0)==99 && reg(UC_ARM64_REG_X5)==0);
    assert(reg(UC_ARM64_REG_SP)==0x30000 && reg(UC_ARM64_REG_TPIDRRO_EL0)==0x32000);
    assert(uc_emu_start(cpu,0x10000,0x10004,0,0)==UC_ERR_OK && reg(UC_ARM64_REG_X0)==100);
    assert(t.close(child) && !t.lookup(child));
    t.exitCurrent(); assert(t.save(cpu));
    t.update();
    assert(t.choose()==0 && t.resume(cpu,0));
    assert(reg(UC_ARM64_REG_PC)==0x10004 && reg(UC_ARM64_REG_X0)==0 && reg(UC_ARM64_REG_X1)==1);
    assert(reg(UC_ARM64_REG_X5)==preserved && reg(UC_ARM64_REG_TPIDRRO_EL0)==0x31000);
    assert(t.lookup(0xffff8000)==&t.current() && !t.lookup(child));
    assert(t.save(cpu));
    t.waitCurrent(wait,1,0,events); t.update();
    assert(t.resume(cpu,0) && reg(UC_ARM64_REG_X0)==pjdv::GuestEvents::timedOut);
    t.waitCurrent(wait,1,-1,events);
    assert(events.close(wait[0]));
    t.update(); assert(t.runnable()==0);
    pjdv::GuestEvents::signal(focus); t.update();
    assert(t.resume(cpu,0) && reg(UC_ARM64_REG_X0)==0 && reg(UC_ARM64_REG_X1)==0);
    t.parkCurrent(-1); assert(t.choose()<0 && !t.wake(child,5) && t.wake(0x100,5));
    assert(t.resume(cpu,0) && reg(UC_ARM64_REG_X0)==5);
    bool expired=false;
    t.onParkTimeout=[&](uint32_t h){ assert(h==0x100); expired=true; };
    t.parkCurrent(0); t.update();
    assert(expired && t.resume(cpu,0) && reg(UC_ARM64_REG_X0)==pjdv::GuestEvents::timedOut);
    t.clear(); uc_close(cpu);
}
