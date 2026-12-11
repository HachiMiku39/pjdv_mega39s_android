// Exercise the same private CPU/VM helpers used by the app. No game code or assets.
#include "../../app/src/main/cpp/GuestBootstrap.cpp"
#include <cassert>
#include <cstdio>

namespace {
void checkGuestClock(Engine& e) {
    static_assert(guestTicksFromNs(1'000'000'000)==19'200'000);
    static_assert(guestTicksFromNs(UINT64_MAX)==uint64_t((__uint128_t(UINT64_MAX)*12)/625));
    const uint32_t code[]={0xd53be001,0xd53be022,0xd53be043,0xd53bd064,0xd40003c1};
    // Read CNTFRQ/CNTPCT/CNTVCT, pass through TPIDRRO, then issue GetSystemTick.
    assert(e.map(kBase,kPage,0,kCode,UC_PROT_READ|UC_PROT_EXEC));
    assert(uc_mem_write(e.cpu,kBase,code,sizeof(code))==UC_ERR_OK);
    uc_hook hook,intr;
    assert(uc_hook_add(e.cpu,&hook,UC_HOOK_INSN,reinterpret_cast<void*>(readGuestCounter),nullptr,1,0,
                       UC_ARM64_INS_MRS)==UC_ERR_OK);
    assert(uc_hook_add(e.cpu,&intr,UC_HOOK_INTR,reinterpret_cast<void*>(interrupt),&e,1,0)==UC_ERR_OK);
    e.writeReg(UC_ARM64_REG_TPIDRRO_EL0,0xcabc);
    e.lastPc=kBase+16;
    uint64_t start=guestTicksNow();
    assert(uc_emu_start(e.cpu,kBase,kBase+sizeof(code),0,0)==UC_ERR_OK && e.reason==-1);
    uint64_t finish=guestTicksNow();
    assert(e.reg(UC_ARM64_REG_X1)==guestCounterHz && e.reg(UC_ARM64_REG_X4)==0xcabc);
    assert(start<=e.reg(UC_ARM64_REG_X2) && e.reg(UC_ARM64_REG_X2)<=e.reg(UC_ARM64_REG_X3));
    assert(e.reg(UC_ARM64_REG_X3)<=e.reg(UC_ARM64_REG_X0) && e.reg(UC_ARM64_REG_X0)<=finish);
    assert(uc_hook_del(e.cpu,hook)==UC_ERR_OK && uc_hook_del(e.cpu,intr)==UC_ERR_OK);
}
uint32_t elfHash(uint32_t h, uint8_t c) {
    h=(h<<4)+c;
    uint32_t top=h&0xf0000000;
    if (top) h^=top>>24;
    return h&~top;
}
void checkHash(Engine& e, uint64_t origin, const std::string& name) {
    assert(!name.empty());
    assert(uc_mem_write(e.cpu,origin,name.c_str(),name.size()+1)==UC_ERR_OK);
    uint32_t expected=0;
    for (uint8_t byte : name) expected=elfHash(expected,byte);
    for (int repeat=0;repeat<2;++repeat) {
        e.writeReg(UC_ARM64_REG_X19,origin); e.writeReg(UC_ARM64_REG_X9,0);
        e.writeReg(UC_ARM64_REG_X10,origin+1); e.writeReg(UC_ARM64_REG_X11,uint8_t(name[0]));
        hashPrefix(e);
        assert(e.reg(UC_ARM64_REG_X10)==origin+name.size());
        assert(e.reg(UC_ARM64_REG_X11)==uint8_t(name.back()));
        assert(elfHash(e.reg(UC_ARM64_REG_X9),e.reg(UC_ARM64_REG_X11))==expected);
    }
}
void checkZero(Engine& e) {
    const uint64_t lo=0x100000;
    assert(e.map(lo,kPage,5*kPage,kCodeData,UC_PROT_READ|UC_PROT_WRITE));
    assert(invalidMemory(e.cpu,UC_MEM_WRITE_UNMAPPED,lo+3*kPage,1,0,&e));
    std::array<uint8_t,kPage> bytes{};
    bytes.fill(0x7f);
    assert(uc_mem_write(e.cpu,lo,bytes.data(),kPage)==UC_ERR_OK);
    assert(uc_mem_write(e.cpu,lo+3*kPage,bytes.data(),kPage)==UC_ERR_OK);
    uint64_t start=lo+128;
    constexpr uint64_t units=512;
    constexpr uint64_t prefix=(units/4-1)*128;
    e.writeReg(UC_ARM64_REG_X12,start+64); e.writeReg(UC_ARM64_REG_X11,units);
    auto residentBefore=e.resident;
    bulkZero(e);
    assert(e.bulkZeroBytes==prefix && e.resident==residentBefore);
    assert(e.reg(UC_ARM64_REG_X12)==start+64+prefix && e.reg(UC_ARM64_REG_X11)==4);
    uint8_t v=0;
    assert(uc_mem_read(e.cpu,start-1,&v,1)==UC_ERR_OK && v==0x7f);
    assert(uc_mem_read(e.cpu,start,&v,1)==UC_ERR_OK && v==0);
    assert(uc_mem_read(e.cpu,lo+3*kPage,&v,1)==UC_ERR_OK && v==0);
    assert(uc_mem_read(e.cpu,lo+kPage,&v,1)==UC_ERR_READ_UNMAPPED);
    assert(invalidMemory(e.cpu,UC_MEM_READ_UNMAPPED,lo+kPage,1,0,&e));
    assert(uc_mem_read(e.cpu,lo+kPage,&v,1)==UC_ERR_OK && v==0);
    std::array<uint64_t,2> q{0,1};
    assert(uc_reg_write(e.cpu,UC_ARM64_REG_Q0,q.data())==UC_ERR_OK);
    e.writeReg(UC_ARM64_REG_X12,start+64); e.writeReg(UC_ARM64_REG_X11,units);
    bulkZero(e);
    assert(e.bulkZeroBytes==prefix && e.reg(UC_ARM64_REG_X11)==units);
}
}
int main() {
    Engine e;
    assert(uc_open(UC_ARCH_ARM64,UC_MODE_ARM,&e.cpu)==UC_ERR_OK);
    checkGuestClock(e);
    assert(e.map(0x200000,kPage*2,0,kCode,UC_PROT_READ));
    checkHash(e,0x200010,"a");
    checkHash(e,0x200020,"xx");
    checkHash(e,0x200ff0,std::string(260,'z')+"LongSharedName");
    checkZero(e);
    uint64_t adjacent=UINT64_MAX;
    assert(uc_mem_write(e.cpu,0x100100,&adjacent,sizeof(adjacent))==UC_ERR_OK);
    SyncMemory host{e};
    assert(!e.sync.signal(host,0x100100,-1).result);
    assert(uc_mem_read(e.cpu,0x100100,&adjacent,sizeof(adjacent))==UC_ERR_OK && adjacent==0xffffffff00000000ull);
    assert(e.sync.signal(host,0x100101,-1).result && e.sync.signal(host,0x200100,-1).result && e.sync.signal(host,0x300000,-1).result);
    assert(!e.sync.signal(host,0x105000,-1).result);
    uint32_t marker=0x4567, observed=0;
    assert(host.writeWord(0x104000,marker));
    assert(mapStackAlias(e,kStack,0x104000,kPage));
    assert(!host.readWord(0x104000,observed));
    assert(host.readWord(kStack,observed) && observed==marker);
    assert(!mapStackAlias(e,kStack+kPage,0x104000,kPage));
    assert(host.writeWord(kStack,marker+1));
    assert(unmapStackAlias(e,kStack,0x104000,kPage));
    assert(!host.readWord(kStack,observed));
    assert(host.readWord(0x104000,observed) && observed==marker+1);
    std::puts("PASS: SysV symbol hash prefixes, cache hits, sparse zero range, prefix guards, nonzero fill fallback, empty condition-variable queue");
}
