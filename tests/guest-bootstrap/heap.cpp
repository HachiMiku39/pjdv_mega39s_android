// Test the production SVC register convention and Unicorn backing for sparse heap pages.
#include "../../app/src/main/cpp/GuestBootstrap.cpp"
#include <cassert>

void svc(Engine& e,uint32_t id) {
    uint32_t instruction=0xd4000001 | (id<<5);
    assert(uc_mem_write(e.cpu,kBase,&instruction,4)==UC_ERR_OK);
    e.lastPc=kBase;
    interrupt(e.cpu,2,&e);
    assert(e.reason==-1);
}
uint64_t resize(Engine& e,uint64_t requested) {
    e.writeReg(UC_ARM64_REG_X1,requested); svc(e,1);
    if (e.reg(UC_ARM64_REG_X0)==0) assert(e.reg(UC_ARM64_REG_X1)==kHeap);
    return e.reg(UC_ARM64_REG_X0);
}
uint64_t info(Engine& e,uint32_t which) {
    e.writeReg(UC_ARM64_REG_X1,which); e.writeReg(UC_ARM64_REG_X2,0xffff8001); e.writeReg(UC_ARM64_REG_X3,0);
    svc(e,0x29); assert(e.reg(UC_ARM64_REG_X0)==0); return e.reg(UC_ARM64_REG_X1);
}
int main() {
    using H=pjdv::GuestHeap;
    Engine e;
    assert(uc_open(UC_ARCH_ARM64,UC_MODE_ARM,&e.cpu)==UC_ERR_OK);
    assert(e.map(kBase,kPage,0,kCode,UC_PROT_READ|UC_PROT_EXEC));
    assert(e.map(kTls,kPage,0,0xc,UC_PROT_READ|UC_PROT_WRITE));
    // Sum of six v1.0.9 NSO spans including BSS, rounded to 2 MiB.
    e.images.push_back({kBase,kBase+3244294144ull});
    e.stackBytes=2ull<<20;
    uint64_t initial=info(e,7);
    assert(info(e,6)==3285ull<<20 && info(e,21)==info(e,6) && info(e,22)==initial);
    const uint64_t size=((H::pool-initial)/H::alignment)*H::alignment;
    assert(size>=180ull<<20 && size<200ull<<20);
    auto initialResident=e.resident;
    assert(resize(e,H::pool+H::alignment)==H::invalidSize);
    assert(resize(e,(4ull<<30)+H::alignment)==H::invalidSize);
    assert(resize(e,size+H::alignment)==H::limitReached && e.heap.size==0);
    assert(resize(e,size)==0 && e.resident==initialResident && info(e,7)==initial+size);
    e.writeReg(UC_ARM64_REG_X0,kTls); e.writeReg(UC_ARM64_REG_X2,kHeap+1234); svc(e,6);
    MemoryInfo mi{}; assert(uc_mem_read(e.cpu,kTls,&mi,sizeof(mi))==UC_ERR_OK);
    assert(mi.base==kHeap && mi.size==size && mi.state==5 && mi.permissions==3);
    SyncMemory mem{e}; uint32_t word=0;
    const uint64_t keep=kHeap+16, tail=kHeap+size-H::alignment;
    assert(mem.writeWord(keep,0xcafe) && mem.writeWord(tail,0xdada));
    assert(mem.writeWord(tail+kPage,0xbcdc) && mem.writeWord(tail+3*kPage,0xabba));
    assert(e.resident==initialResident+4*kPage);
    assert(mapStackAlias(e,kStack,tail,2*kPage));
    assert(resize(e,size-H::alignment)==H::invalidState && e.heap.size==size);
    assert(mem.writeWord(kStack,0xffca));
    assert(unmapStackAlias(e,kStack,tail,2*kPage));
    assert(e.aliasBackings.empty() && mem.readWord(tail,word) && word==0xffca);
    assert(resize(e,size-H::alignment)==0 && e.resident==initialResident+kPage && !mem.readWord(tail,word));
    assert(mem.readWord(keep,word) && word==0xcafe);
    assert(resize(e,size)==0 && mem.readWord(tail,word) && word==0);
    assert(resize(e,0)==0 && e.resident==initialResident && !mem.readWord(keep,word));
    assert(info(e,7)==initial);
    assert(resize(e,2*H::alignment)==0);
    e.writeReg(UC_ARM64_REG_X0,kHeap+kPage-8); e.writeReg(UC_ARM64_REG_X2,kHeap); svc(e,6);
    assert(uc_mem_read(e.cpu,kHeap+kPage-8,&mi,sizeof(mi))==UC_ERR_OK && mi.state==5);
    assert(e.resident==initialResident+2*kPage);
    // Exhaustion of the host budget is bounded and distinct from the guest-visible limit.
    e.resident=kMaxResident;
    assert(!mem.writeWord(kHeap+2*kPage,1) && e.reason==kBacking);
}
