#include "../../app/src/main/cpp/GuestBootstrap.cpp"
#include <cassert>
static void svc(Engine& e,uint32_t n) {
    uint32_t i=0xd4000001|(n<<5);
    assert(uc_mem_write(e.cpu,kBase,&i,4)==UC_ERR_OK);
    e.lastPc=kBase;
    interrupt(e.cpu,2,&e);
    assert(e.reason==-1);
}
static uint32_t create(Engine& e,uint64_t source,uint64_t size,uint32_t perm,uint32_t rc) {
    e.writeReg(UC_ARM64_REG_X1,source); e.writeReg(UC_ARM64_REG_X2,size); e.writeReg(UC_ARM64_REG_X3,perm);
    svc(e,0x15); assert(e.reg(UC_ARM64_REG_X0)==rc);
    return uint32_t(e.reg(UC_ARM64_REG_X1));
}
static MemoryInfo query(Engine& e,uint64_t q) {
    e.writeReg(UC_ARM64_REG_X0,kTls); e.writeReg(UC_ARM64_REG_X2,q);
    svc(e,6); MemoryInfo m{}; assert(uc_mem_read(e.cpu,kTls,&m,sizeof(m))==UC_ERR_OK);
    return m;
}
static uint32_t nativePerm(Engine& e,uint64_t q) {
    uc_mem_region* r=nullptr; uint32_t n=0,perm=0xff; assert(uc_mem_regions(e.cpu,&r,&n)==UC_ERR_OK);
    for (uint32_t i=0;i<n;++i) if (r[i].begin<=q && q<=r[i].end) perm=r[i].perms;
    uc_free(r); return perm;
}
int main() {
    Engine e; assert(uc_open(UC_ARCH_ARM64,UC_MODE_ARM,&e.cpu)==UC_ERR_OK);
    assert(e.map(kBase,kPage,0,kCode,5));
    assert(e.map(kTls,kPage,0,0xc,3));
    const uint64_t data=0x54d2f000;
    assert(e.map(data,kPage,kPage*0x3c0,kCodeData,3));
    uint32_t word=0x12345678;
    assert(uc_mem_write(e.cpu,data,&word,4)==UC_ERR_OK);
    const uint64_t size=0x3c0000,resident=e.resident;
    uint32_t h=create(e,data,size,0,0);
    assert(h && nativePerm(e,data)==0 && !e.accessible(data,1,1));
    assert(e.resident==resident && nativePerm(e,data+kPage)==0xff);
    assert(!invalidMemory(e.cpu,UC_MEM_READ_UNMAPPED,data+kPage,4,0,&e) && e.reason==kFault); e.reason=-1;
    auto locked=query(e,data+42);
    assert(locked.base==data && locked.size==size && locked.permissions==0 && (locked.attributes&1));
    auto outside=query(e,data+size);
    assert(outside.base==data+size && outside.size==kPage && outside.permissions==3 && !outside.attributes);
    create(e,data,size,3,0xd401); create(e,data+1,size,3,0xcc01); create(e,data,5,0,0xca01);
    create(e,data,size,2,0xd801);
    auto reference=e.serviceManager.transfers.retain(h);
    e.writeReg(UC_ARM64_REG_X0,h); svc(e,0x16); assert(e.reg(UC_ARM64_REG_X0)==0);
    assert(!e.serviceManager.transfers.has(h) && nativePerm(e,data)==0 && e.resident==resident);
    reference.reset(); assert(releaseTransferPages(e)); assert(nativePerm(e,data)==3);
    uint32_t copy=0; assert(uc_mem_read(e.cpu,data,&copy,4)==UC_ERR_OK && copy==word);
    h=create(e,data,size,1,0);
    assert(e.accessible(data,4,1) && !e.accessible(data,4,2) && nativePerm(e,data)==1);
    assert(invalidMemory(e.cpu,UC_MEM_READ_UNMAPPED,data+kPage,4,0,&e));
    assert(nativePerm(e,data+kPage)==1 && e.resident==resident+kPage);
    e.writeReg(UC_ARM64_REG_X0,h); svc(e,0x16); assert(nativePerm(e,data+kPage)==3);
    h=create(e,data,kPage,3,0);
    assert(!mapStackAlias(e,kStack,data,kPage));
    e.writeReg(UC_ARM64_REG_X0,h); svc(e,0x16);
    assert(mapStackAlias(e,kStack,data,kPage)); create(e,data,kPage,3,0xd401);
    assert(unmapStackAlias(e,kStack,data,kPage));
    e.writeReg(UC_ARM64_REG_X1,2ull<<20); svc(e,1); assert(!e.reg(UC_ARM64_REG_X0));
    h=create(e,kHeap,kPage,0,0);
    e.writeReg(UC_ARM64_REG_X1,0); svc(e,1); assert(e.reg(UC_ARM64_REG_X0)==0xd401);
    e.writeReg(UC_ARM64_REG_X0,h); svc(e,0x16);
    e.writeReg(UC_ARM64_REG_X1,0); svc(e,1); assert(!e.reg(UC_ARM64_REG_X0));
}
