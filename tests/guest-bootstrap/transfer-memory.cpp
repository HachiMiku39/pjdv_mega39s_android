#include "../../app/src/main/cpp/GuestTransferMemory.hpp"
#include <cassert>
#include <cstdio>

int main() {
    pjdv::GuestTransferMemory transfers;
    assert(!transfers.create(1,4096,0) && !transfers.create(0x4000,0,1));
    assert(!transfers.create(0x4000,4096,2) && !transfers.create(UINT64_MAX-4095,4096,1));
    auto a=transfers.create(0x4000,0x2000,0), b=transfers.create(0x6000,4096,1);
    assert(a && b && a!=b && !transfers.create(0x3000,0x2000,3));
    assert(!transfers.permits(0x3fff,2,1) && transfers.permits(0x2000,0x2000,3));
    assert(transfers.permits(0x6000,0x1000,1) && !transfers.permits(0x6fff,2,2));
    uint64_t lo=0x1000,hi=0x10000; uint32_t p=3,attrs=0;
    transfers.describe(0x6fff,lo,hi,p,attrs);
    assert(lo==0x6000 && hi==0x7000 && p==1 && attrs==1);
    auto copy=transfers.retain(a); assert(copy && transfers.close(a));
    assert(!transfers.retain(a) && !transfers.close(a));
    unsigned released=0;
    auto restore=[&](const pjdv::GuestTransferMemory::Region& r){assert(r.address==0x4000 || r.address==0x6000);++released;};
    transfers.collect(restore); assert(!released && !transfers.permits(0x4000,1,1));
    copy.reset(); transfers.collect(restore);
    assert(released==1 && transfers.permits(0x4000,1,3) && !transfers.permits(0x6000,1,2));
    lo=0x1000; hi=0x10000; p=3; attrs=0;
    transfers.describe(0x5fff,lo,hi,p,attrs); assert(lo==0x1000 && hi==0x6000 && p==3 && !attrs);
    assert(transfers.close(b)); transfers.collect(restore); assert(released==2);
    assert(transfers.create(0x4000,0x3000,3)!=a);
    puts("Transfer handle lifetime, region boundaries and owner permissions passed.");
}
