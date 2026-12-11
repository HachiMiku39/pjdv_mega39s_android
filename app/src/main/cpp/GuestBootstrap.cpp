#include <jni.h>
#include "GuestNvnDispatch.hpp"
#include <unordered_set>
#ifdef __ANDROID__
#include <android/log.h>
#include "GuestPresentationBridge.h"
#include "GuestSpriteGpuDraw.h"
#include "GuestViConsumer.hpp"
#endif
#include "GuestThreads.hpp"
#include "GuestThreadSync.hpp"
#include "GuestNpad.hpp"
#include "GuestHeap.hpp"
#include "GuestCacheAttributes.hpp"
#include <thread>
#include "GuestServiceManager.hpp"
#include <unicorn/unicorn.h>
#include <unicorn/arm64.h>
#include <lz4.h>
#include <algorithm>
#include <array>
#include <chrono>
#include <cstdint>
#include <memory>
#include <cstdlib>
#include <string>
#include <unordered_map>
#include <vector>

namespace {
constexpr uint64_t kBase = 0x8000000, kLimit = 1ull << 39;
constexpr uint64_t kAlias=0x1000000000, kAliasSize=64ull<<30, kHeap=0x3000000000, kHeapSize=6ull<<30;
constexpr uint64_t kStackRegionSize=4ull<<30;
constexpr uint64_t kStack = 0x7000000000, kTls = 0x7100000000;
constexpr uint64_t kPage = 4096, kMaxInstructions = 120'000'000, kMaxResident = 128ull << 20;
constexpr int kCode = 3, kCodeData = 4, kHeapData = 5;
constexpr uint64_t kMainThreadHandle=0x100;
constexpr int kSvcStop = 0, kFault = 1, kCount = 2, kTime = 3, kException = 4, kUnresolved = 5, kBacking = 6, kEngine = 7, kIpcService = 8, kIpcRequest = 9, kIpcMessage = 10, kGuestBreak = 13, kGuestExit = 14;
uint64_t pages(uint64_t n) { return (n+kPage-1)&~(kPage-1); }

// The game's SDK directly reads CNTPCT_EL0 and converts its ticks at 19.2 MHz.
// Use the host's monotonic clock for guest deadlines independently of CPU speed.
constexpr uint64_t guestCounterHz=19'200'000;
constexpr uint64_t guestTicksFromNs(uint64_t ns) {
    return (ns/625)*12 + (ns%625)*12/625;
}
uint64_t guestTicksNow() {
    const auto elapsed=std::chrono::steady_clock::now().time_since_epoch();
    return guestTicksFromNs(uint64_t(std::chrono::duration_cast<std::chrono::nanoseconds>(elapsed).count()));
}

uint32_t readGuestCounter(uc_engine* cpu,uc_arm64_reg target,const uc_arm64_cp_reg* sys,void*) {
    // S3_3_C14_C0_{0,1,2} are CNTFRQ, CNTPCT, and CNTVCT respectively.
    if (sys->op0!=3 || sys->op1!=3 || sys->crn!=14 || sys->crm || sys->op2>2) return 0;
    const uint64_t value=sys->op2 ? guestTicksNow() : guestCounterHz;
    if (target!=UC_ARM64_REG_XZR) uc_reg_write(cpu,target,&value);
    return 1;
}

void error(JNIEnv* env, const char* message) {
    if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"),message);
}
struct Range {
    uint64_t lo, hi, initializedEnd;
    uint32_t type, permissions;
};
struct Image { uint64_t base, end; };
struct AliasBacking {
    uint64_t source,size;
    std::unique_ptr<uint8_t, decltype(&std::free)> data;
};
struct StackAlias { uint64_t source,destination,size; };


struct Engine {
    uc_engine* cpu = nullptr;
    std::vector<Range> ranges;
    std::vector<Image> images;
    std::vector<AliasBacking> aliasBackings;
    std::vector<StackAlias> aliases;
    uint64_t mappingCalls=0, processCalls=0;
    struct HashPrefix { uint32_t hash, last; uint64_t terminator; };
    std::unordered_map<uint64_t,HashPrefix> symbolPrefixes;
    std::array<uint64_t,4> entropy;
    uint64_t infoCalls=0, threadCalls=0; int infoId=-1, priority=0, idealCore=0;
    uint64_t stackBytes = 0, resident = 0, instructions = 0, lastPc = kBase, queries = 0, debug = 0, bulkZeroBytes = 0;
    int reason = -1, svc = -1;
    uint32_t breakReason=0;
    bool reportedMissingSymbol = false, needsServiceManager = false;
    pjdv::GuestServiceManager serviceManager;
    pjdv::GuestThreads threads;
    pjdv::GuestHeap heap;
    pjdv::GuestCacheAttributes cacheAttributes;
    pjdv::GuestThreadSync sync;
    std::array<int,64> preferredCores{};
    uint32_t coreMask=0; uint64_t priorityMask=0;
    std::array<uint64_t,2> entryHits{};
    pjdv::GuestNvnDispatch nvn;
    pjdv::GuestSpriteGeometry::Hash shaderFingerprint;
    std::unordered_set<uint64_t> nvnWatches;
    uint64_t graphicsSession{}, graphicsRun{};
    uint32_t entryMask=0;
#ifdef __ANDROID__
    pjdv::GuestViConsumer viDisplay;
    struct IpcStep { uint64_t instructions; uint32_t thread,kind; int32_t command; pjdv::SmStatus status; };
    std::array<IpcStep,12> recentIpc{};
    uint64_t ipcSequence=0;
    uint64_t faultAddress=0; int faultSize=0; uc_mem_type faultAccess{};
#endif
    uint64_t ipcCalls=0, requestedService=0;
    int32_t ipcCommand=-1;
    ~Engine() { threads.clear(); if (cpu) uc_close(cpu); }

    uint64_t otherPoolCharges() const {
        uint64_t total=0;
        for (const auto& image:images) total+=image.end-image.base;
        return pjdv::GuestHeap::chargeImages(total)+stackBytes+std::max<size_t>(threads.size(),1)*kPage;
    }

    bool map(uint64_t lo, uint64_t bytes, uint64_t reserve, uint32_t type, uint32_t perm) {
        uint64_t backed = pages(bytes);
        uint64_t size = pages(bytes + reserve);
        if (!size || lo >= kLimit || size > kLimit - lo || backed > kMaxResident-resident) return false;
        for (const Range& r : ranges) if (r.lo < lo+size && lo < r.hi) return false;
        if (uc_mem_map(cpu,lo,backed,perm)!=UC_ERR_OK) return false;
        ranges.push_back({lo,lo+size,lo+backed,type,perm});
        resident += backed;
        return true;
    }
    bool kernelLocked(uint64_t lo,uint64_t size) const {
        return serviceManager.transfers.overlaps(lo,size) || serviceManager.ioctls.overlapsPinned(lo,size);
    }
    bool accessible(uint64_t lo, uint64_t size, uint32_t permission) const {
        if (lo>=kLimit || size>kLimit-lo) return false;
        if (size && !serviceManager.transfers.permits(lo,size,permission)) return false;
        for (const auto& a:aliases) if (lo<a.source+a.size && a.source<lo+size) return false;
        for (const Range& r : ranges)
            if (lo>=r.lo && lo<=r.hi && size<=r.hi-lo && (r.permissions&permission)==permission) return true;
        return false;
    }
    void stop(int result) { reason = result; uc_emu_stop(cpu); }
    uint64_t reg(int index) const { uint64_t value=0; uc_reg_read(cpu,index,&value); return value; }
    void writeReg(int index, uint64_t value) { uc_reg_write(cpu,index,&value); }
};

// At this instruction in the SHA-verified DIVA rtld, one loop iteration stores Q0
// eight times, advances X12 by 128 and subtracts four from X11. The final original
// iteration produces NZCV and the branch normally. Restrict this to single-threaded
// initialization and proven writable ranges; first access to sparse BSS reads zero.
void bulkZero(Engine& e) {
    constexpr uint64_t block = 128;
    uint64_t units=e.reg(UC_ARM64_REG_X11), cursor=e.reg(UC_ARM64_REG_X12);
    if (units<128 || units%4 || cursor<64) return;
    uint64_t start=cursor-64;
    if (start>=kLimit || units>(kLimit-start)/32) return;
    uint64_t size=(units/4-1)*block;
    const bool isData=std::any_of(e.ranges.begin(),e.ranges.end(),[&](const Range& r){
        return r.type==kCodeData && r.lo<=start && start<r.hi && size+block<=r.hi-start;
    });
    if (!isData || !e.accessible(start,size+block,UC_PROT_WRITE)) return;
    std::array<uint64_t,2> q{};
    if (uc_reg_read(e.cpu,UC_ARM64_REG_Q0,q.data())!=UC_ERR_OK || q[0] || q[1]) return;
    uc_mem_region* mapped=nullptr; uint32_t count=0;
    if (uc_mem_regions(e.cpu,&mapped,&count)!=UC_ERR_OK) return;
    static constexpr std::array<uint8_t,16384> zero{};
    for (uint32_t i=0;i<count;++i) {
        uint64_t address=std::max(start,mapped[i].begin), end=std::min(start+size,mapped[i].end+1);
        while (address<end) {
            size_t n=std::min<uint64_t>(end-address,zero.size());
            if (uc_mem_write(e.cpu,address,zero.data(),n)!=UC_ERR_OK) {
                uc_free(mapped); e.stop(kEngine); return;
            }
            address+=n;
        }
    }
    uc_free(mapped);
    e.writeReg(UC_ARM64_REG_X12,cursor+size);
    e.writeReg(UC_ARM64_REG_X11,4);
    e.bulkZeroBytes+=size;
}

// This verified loop computes the SysV ELF string hash. Evaluate only its prefix
// for strings on immutable guest pages. Let the CPU consume the last byte, set
// registers/flags and perform the original bucket/chain lookup and relocation.
void hashPrefix(Engine& e) {
    uint64_t origin=e.reg(UC_ARM64_REG_X19), next=e.reg(UC_ARM64_REG_X10);
    if (next!=origin+1 || e.reg(UC_ARM64_REG_X9)!=0) return;
    Engine::HashPrefix result{};
    auto cached=e.symbolPrefixes.find(origin);
    if (cached!=e.symbolPrefixes.end()) result=cached->second;
    else {
        const auto region=std::find_if(e.ranges.begin(),e.ranges.end(),[&](const Range& r){
            return r.lo<=origin && next<r.hi && (r.permissions&UC_PROT_READ) && !(r.permissions&UC_PROT_WRITE);
        });
        if (region==e.ranges.end()) return;
        uint32_t current=uint32_t(e.reg(UC_ARM64_REG_X11))&255;
        if (!current) return;
        const uint64_t limit=std::min(region->hi,next+4096);
        std::array<uint8_t,128> text;
        while (!result.terminator && next<limit) {
            size_t n=std::min<uint64_t>(text.size(),limit-next);
            if (uc_mem_read(e.cpu,next,text.data(),n)!=UC_ERR_OK) return;
            for (size_t i=0;i<n;++i) {
                const auto byte=text[i];
                if (!byte) { result.last=current; result.terminator=next+i; break; }
                uint32_t h=(result.hash<<4)+current;
                const auto high=h&0xf0000000u;
                result.hash=(h^(high>>24))&~high;
                current=byte;
            }
            next+=n;
        }
        if (!result.terminator || result.terminator==origin+1) return;
        if (e.symbolPrefixes.size()<65536) e.symbolPrefixes.emplace(origin,result);
    }
    e.writeReg(UC_ARM64_REG_X9,result.hash);
    e.writeReg(UC_ARM64_REG_X10,result.terminator);
    e.writeReg(UC_ARM64_REG_X11,result.last);
}

void code(uc_engine*, uint64_t address, uint32_t, void* context) {
    auto& e = *static_cast<Engine*>(context);
    e.lastPc=address;
    ++e.instructions;
    if (e.threads.size()>1 || !e.aliases.empty()) return;
    if (address==kBase+0x190c) bulkZero(e);
    else if (address==kBase+0x840) hashPrefix(e);
}

bool invalidMemory(uc_engine*, uc_mem_type access, uint64_t address, int length, int64_t, void* context) {
    auto& e=*static_cast<Engine*>(context);
#ifdef __ANDROID__
    e.faultAddress=address; e.faultSize=length; e.faultAccess=access;
#endif
    if (access==UC_MEM_READ_UNMAPPED || access==UC_MEM_WRITE_UNMAPPED) {
        const auto needed=access==UC_MEM_READ_UNMAPPED ? UC_PROT_READ : UC_PROT_WRITE;
        if (length<=0 || !e.accessible(address,uint64_t(length),needed)) { e.stop(kFault); return false; }
        for (const Range& r : e.ranges) {
            if ((r.type!=kCodeData && r.type!=kHeapData) || length<=0 || address<r.initializedEnd ||
                address>=r.hi || uint64_t(length)>r.hi-address) continue;
            bool added=false;
            for (uint64_t page=address&~(kPage-1);page<address+uint64_t(length);page+=kPage) {
                uint8_t residentByte=0;
                if (uc_mem_read(e.cpu,page,&residentByte,1)==UC_ERR_OK) continue;
                if (e.resident+kPage>kMaxResident) { e.stop(kBacking); return false; }
                uint64_t lo=r.lo,hi=r.hi;
                uint32_t perm=r.permissions,attributes=0;
                e.serviceManager.transfers.describe(page,lo,hi,perm,attributes);
                if (uc_mem_map(e.cpu,page,kPage,perm)!=UC_ERR_OK) { e.stop(kEngine); return false; }
                e.resident+=kPage;
                added=true;
            }
            if (added) {
#ifdef __ANDROID__
                e.faultSize=0;
#endif
                return true;
            }
        }
    }
    e.stop(address==0 && access==UC_MEM_FETCH_UNMAPPED && e.reportedMissingSymbol ? kUnresolved : kFault);
    return false;
}

struct SyncMemory {
    Engine& e;
    bool readWord(uint64_t addr,uint32_t& word) {
        if (!e.accessible(addr,sizeof(word),UC_PROT_READ)) return false;
        auto rc=uc_mem_read(e.cpu,addr,&word,sizeof(word));
        if (rc==UC_ERR_READ_UNMAPPED && invalidMemory(e.cpu,UC_MEM_READ_UNMAPPED,addr,4,0,&e))
            rc=uc_mem_read(e.cpu,addr,&word,sizeof(word));
        return rc==UC_ERR_OK;
    }
    bool writeWord(uint64_t addr,uint32_t word) {
        if (!e.accessible(addr,sizeof(word),UC_PROT_WRITE)) return false;
        auto rc=uc_mem_write(e.cpu,addr,&word,sizeof(word));
        if (rc==UC_ERR_WRITE_UNMAPPED && invalidMemory(e.cpu,UC_MEM_WRITE_UNMAPPED,addr,4,0,&e))
            rc=uc_mem_write(e.cpu,addr,&word,sizeof(word));
        return rc==UC_ERR_OK;
    }
    int priority(uint32_t h) {
        auto* t=e.threads.lookup(h);
        return t ? t->priority : -1;
    }
    void wake(uint32_t h,uint32_t rc) { e.threads.wake(h,rc); }
};

// Rebind a bounded writable NSO range to host-owned backing shared by the two
// guest addresses. The original address becomes inaccessible until UnmapMemory.
// Unicorn owns neither map_ptr buffer; they remain alive through uc_close().
bool mapStackAlias(Engine& e,uint64_t dest,uint64_t src,uint64_t size) {
    if (!size || size>(16ull<<20) || (dest|src|size)%kPage ||
        dest<kStack || dest>=kStack+kStackRegionSize || size>kStack+kStackRegionSize-dest ||
        !e.accessible(src,size,UC_PROT_READ|UC_PROT_WRITE) ||
        e.kernelLocked(src,size)) return false;
    bool writableData=false;
    for(const auto& r:e.ranges) {
        if (r.lo<dest+size && dest<r.hi) return false;
        if ((r.type==kCodeData || r.type==kHeapData) && r.lo<=src && src+size<=r.hi) writableData=true;
    }
    if (!writableData) return false;
    uint8_t* bytes=nullptr;
    for (const auto& b:e.aliasBackings) {
        if (b.source<=src && src+size<=b.source+b.size) { bytes=b.data.get()+src-b.source; break; }
        if (b.source<src+size && src<b.source+b.size) return false;
    }
    if (!bytes) {
        if (e.aliasBackings.size()>=1024) return false;
        void* data=nullptr;
        if (posix_memalign(&data,kPage,size)!=0) return false;
        AliasBacking backing{src,size,{static_cast<uint8_t*>(data),std::free}};
        bytes=backing.data.get();
        std::vector<uint64_t> existing;
        uint64_t additional=0;
        for(uint64_t index=0;index<size;index+=kPage) {
            auto status=uc_mem_read(e.cpu,src+index,bytes+index,kPage);
            if (status==UC_ERR_OK) existing.push_back(src+index);
            else if (status==UC_ERR_READ_UNMAPPED) { std::fill_n(bytes+index,kPage,0); additional+=kPage; }
            else return false;
        }
        if (additional>kMaxResident-e.resident) return false;
        // Any Unicorn failure after the first rebind is terminal for this bounded session.
        e.aliasBackings.emplace_back(std::move(backing));
        for(uint64_t page:existing) if (uc_mem_unmap(e.cpu,page,kPage)!=UC_ERR_OK) return false;
        if (uc_mem_map_ptr(e.cpu,src,size,UC_PROT_NONE,bytes)!=UC_ERR_OK) return false;
        e.resident+=additional;
    } else if (uc_mem_protect(e.cpu,src,size,UC_PROT_NONE)!=UC_ERR_OK) return false;
    if (uc_mem_map_ptr(e.cpu,dest,size,UC_PROT_READ|UC_PROT_WRITE,bytes)!=UC_ERR_OK) return false;
    e.aliases.push_back({src,dest,size});
    e.ranges.push_back({dest,dest+size,dest+size,0xb,UC_PROT_READ|UC_PROT_WRITE});
    return true;
}

bool unmapStackAlias(Engine& e,uint64_t dest,uint64_t src,uint64_t size) {
    auto alias=std::find_if(e.aliases.begin(),e.aliases.end(),[&](const StackAlias& a){
        return a.source==src && a.destination==dest && a.size==size;
    });
    if (alias==e.aliases.end() || uc_mem_unmap(e.cpu,dest,size)!=UC_ERR_OK) return false;
    if (src>=kHeap && src-kHeap<e.heap.size) {
        // Restore ordinary heap pages so later shrink/grow can discard the old
        // alias backing, even if the shrink boundary would split that buffer.
        const auto b=std::find_if(e.aliasBackings.begin(),e.aliasBackings.end(),[&](const AliasBacking& item){
            return item.source==src && item.size==size;
        });
        if (b==e.aliasBackings.end() || uc_mem_unmap(e.cpu,src,size)!=UC_ERR_OK ||
            uc_mem_map(e.cpu,src,size,UC_PROT_READ|UC_PROT_WRITE)!=UC_ERR_OK ||
            uc_mem_write(e.cpu,src,b->data.get(),size)!=UC_ERR_OK) return false;
        e.aliasBackings.erase(b);
    } else if (uc_mem_protect(e.cpu,src,size,UC_PROT_READ|UC_PROT_WRITE)!=UC_ERR_OK) return false;
    e.aliases.erase(alias);
    e.ranges.erase(std::remove_if(e.ranges.begin(),e.ranges.end(),[&](const Range& r){return r.lo==dest;}),e.ranges.end());
    return true;
}

// The AArch64 SVC ABI writes MemoryInfo through X0 and returns PageInfo in W1.
struct MemoryInfo {
    uint64_t base, size;
    uint32_t state, attributes, permissions, ipcReferences, deviceReferences, padding;
};
static_assert(sizeof(MemoryInfo)==40);

// Only resident pages have Unicorn permissions. Lazy heap/BSS pages inherit
// the registry's current permissions when they first fault in.
bool protectResident(Engine& e,uint64_t address,uint64_t size,uint32_t permissions) {
    uc_mem_region* regions=nullptr;
    uint32_t count=0;
    if (uc_mem_regions(e.cpu,&regions,&count)!=UC_ERR_OK) return false;
    bool ok=true;
    for (uint32_t i=0;i<count && ok;++i) {
        const uint64_t lo=std::max(address,regions[i].begin),hi=std::min(address+size,regions[i].end+1);
        if (lo<hi && regions[i].perms!=permissions)
            ok=uc_mem_protect(e.cpu,lo,hi-lo,permissions)==UC_ERR_OK;
    }
    uc_free(regions);
    return ok;
}

bool releaseTransferPages(Engine& e) {
    bool ok=true;
    e.serviceManager.transfers.collect([&](const pjdv::GuestTransferMemory::Region& region){
        if (!protectResident(e,region.address,region.size,UC_PROT_READ|UC_PROT_WRITE)) ok=false;
    });
    if (!ok) e.stop(kEngine);
    return ok;
}

void interrupt(uc_engine*, uint32_t exception, void* context) {
    auto& e=*static_cast<Engine*>(context);
    uint32_t op=0;
    if (exception!=2 || uc_mem_read(e.cpu,e.lastPc,&op,sizeof(op))!=UC_ERR_OK ||
        (op&0xffe0001f)!=0xd4000001) { e.stop(kException); return; }
    e.svc=int((op>>5)&0xffff);
    uint64_t arg=e.reg(UC_ARM64_REG_X0);
    if (e.svc==0x1e) {
        ++e.infoCalls; e.writeReg(UC_ARM64_REG_X0,guestTicksNow()); return;
    }
    if (e.svc==0x07) { ++e.processCalls; e.stop(kGuestExit); return; }
    if (e.svc==0x26) {
        ++e.processCalls;
        const uint32_t reason=uint32_t(arg);
        if (reason & 0x80000000u) return; // Debug notification with no debugger attached.
        e.breakReason=reason;
        e.stop(kGuestBreak); return;
    }
    if (e.svc==1) {
        const auto size=e.reg(UC_ARM64_REG_X1);
        const bool activeAlias=std::any_of(e.aliases.begin(),e.aliases.end(),[&](const StackAlias& a){
            return a.source>=kHeap && a.source-kHeap<e.heap.size && a.source-kHeap+a.size>size;
        });
        const bool lockedPages=size<e.heap.size && (e.kernelLocked(kHeap+size,e.heap.size-size) ||
            e.cacheAttributes.overlaps(kHeap+size,e.heap.size-size));
        auto rc=e.heap.validate(size,kHeapSize,e.otherPoolCharges(),activeAlias || lockedPages);
        if (!rc && size>e.heap.size) {
            for (const auto& r:e.ranges)
                if (r.type!=kHeapData && r.lo<kHeap+size && kHeap+e.heap.size<r.hi)
                    rc=pjdv::GuestHeap::invalidState;
        }
        if (!rc) {
            if (size<e.heap.size && !pjdv::GuestHeap::discard(e.cpu,kHeap+size,kHeap+e.heap.size,e.resident)) {
                e.stop(kEngine); return;
            }
            auto range=std::find_if(e.ranges.begin(),e.ranges.end(),[](const Range& r){return r.type==kHeapData;});
            if (range!=e.ranges.end()) {
                if (size) range->hi=kHeap+size; else e.ranges.erase(range);
            } else if (size) e.ranges.push_back({kHeap,kHeap+size,kHeap,kHeapData,UC_PROT_READ|UC_PROT_WRITE});
            e.heap.size=size;
            e.writeReg(UC_ARM64_REG_X1,kHeap);
        }
        e.writeReg(UC_ARM64_REG_X0,rc); return;
    }
    if (e.svc==4 || e.svc==5) {
        const auto source=e.reg(UC_ARM64_REG_X1), size=e.reg(UC_ARM64_REG_X2);
        if (e.kernelLocked(source,size) || (e.svc==4 && e.cacheAttributes.overlaps(source,size)) ||
            (e.svc==5 && e.kernelLocked(arg,size))) {
            e.writeReg(UC_ARM64_REG_X0,pjdv::GuestHeap::invalidState); return;
        }
        const bool ok=e.svc==4 ? mapStackAlias(e,arg,source,size) : unmapStackAlias(e,arg,source,size);
        if (!ok) { e.stop(kFault); return; }
        ++e.mappingCalls; e.writeReg(UC_ARM64_REG_X0,0); return;
    }
    if (e.svc==3) {
        const uint64_t size=e.reg(UC_ARM64_REG_X1);
        const uint32_t mask=uint32_t(e.reg(UC_ARM64_REG_X2)), attr=uint32_t(e.reg(UC_ARM64_REG_X3));
        uint32_t rc=0;
        if (arg%kPage) rc=0xcc01; // InvalidAddress
        else if (!size || size%kPage) rc=0xca01; // InvalidSize
        else if (size>UINT64_MAX-arg) rc=0xd401; // InvalidCurrentMemory
        else if ((mask&~8u) || (attr&~mask)) rc=0xe801; // InvalidCombination
        else if (arg>=kLimit || size>kLimit-arg || e.serviceManager.transfers.overlaps(arg,size))
            rc=0xd401;
        else {
            const Range* block=nullptr;
            for (const auto& r:e.ranges)
                if (r.lo<=arg && arg<r.hi) { block=&r; break; }
            if (!block || size>block->hi-arg || !e.accessible(arg,size,0) ||
                (mask && block->type!=kHeapData && block->type!=kCodeData)) rc=0xd401;
            else if (mask && !e.cacheAttributes.update(arg,arg+size,attr!=0)) rc=0xce01; // OutOfResource
        }
        ++e.mappingCalls;
        e.writeReg(UC_ARM64_REG_X0,rc); return;
    }
    if (e.svc==6) {
        const uint64_t q=e.reg(UC_ARM64_REG_X2);
        MemoryInfo info{};
        if (q>=kLimit) { info.base=kLimit; info.size=0-kLimit; info.state=0x10; }
        else {
            uint64_t lo=0,hi=kLimit;
            for (const Range& r : e.ranges) {
                if (q>=r.lo && q<r.hi) { lo=r.lo; hi=r.hi; info.state=r.type; info.permissions=r.permissions; break; }
                if (r.hi<=q) lo=std::max(lo,r.hi);
                if (r.lo>q) hi=std::min(hi,r.lo);
            }
            for (const auto& a:e.aliases) {
                if (a.source<=q && q<a.source+a.size) {
                    lo=a.source; hi=a.source+a.size; info.permissions=0; info.attributes=1; break;
                }
                if (a.source>q) hi=std::min(hi,a.source);
                else lo=std::max(lo,a.source+a.size);
            }
            e.serviceManager.transfers.describe(q,lo,hi,info.permissions,info.attributes);
            e.serviceManager.ioctls.describe(q,lo,hi,info.attributes,info.deviceReferences);
            e.cacheAttributes.describe(q,lo,hi,info.attributes);
            info.base=lo; info.size=hi-lo;
        }
        if (!e.accessible(arg,sizeof(info),UC_PROT_WRITE)) { e.stop(kFault); return; }
        auto written=uc_mem_write(e.cpu,arg,&info,sizeof(info));
        if (written==UC_ERR_WRITE_UNMAPPED && invalidMemory(e.cpu,UC_MEM_WRITE_UNMAPPED,arg,sizeof(info),0,&e))
            written=uc_mem_write(e.cpu,arg,&info,sizeof(info));
        if (written!=UC_ERR_OK) { if(e.reason<0) e.stop(kFault); return; }
        ++e.queries; e.writeReg(UC_ARM64_REG_X0,0); e.writeReg(UC_ARM64_REG_X1,0);
        return;
    }
    if (e.svc==0x27) {
        const auto size=e.reg(UC_ARM64_REG_X1);
        if (size>4096 || !e.accessible(arg,size,UC_PROT_READ)) { e.stop(kFault); return; }
        std::array<char,4097> bytes{};
        if (size && uc_mem_read(e.cpu,arg,bytes.data(),size)!=UC_ERR_OK) { e.stop(kFault); return; }
        // Consume the guest message without exporting game strings or file paths to logcat.
        if (std::string(bytes.data(),size).find("Unresolved symbol")!=std::string::npos) e.reportedMissingSymbol=true;
        ++e.debug; e.writeReg(UC_ARM64_REG_X0,0);
        return;
    }
    if ((e.svc>=0x08 && e.svc<=0x10) || e.svc==0x25) {
        constexpr uint32_t badHandle=0xe401, badPriority=0xe001, badCore=0xe201,
                           badAddress=0xcc01, exhausted=0xce01, badState=0xfa01,
                           badCombination=0xe801;
        const uint64_t x1=e.reg(UC_ARM64_REG_X1),x2=e.reg(UC_ARM64_REG_X2);
        const auto allowedPriority=[&](int v){return v>=0 && v<64 && (e.priorityMask&(1ull<<v));};
        const auto allowedCore=[&](int v){return v>=0 && v<4 && (e.coreMask&(1u<<v));};
        uint32_t rc=0;
        ++e.threadCalls;
        switch (e.svc) {
        case 0x08: {
            const uint64_t sp=e.reg(UC_ARM64_REG_X3);
            int priority=int32_t(e.reg(UC_ARM64_REG_X4)),core=int32_t(e.reg(UC_ARM64_REG_X5));
            if (core==-2) core=e.idealCore;
            if (!allowedCore(core)) { rc=badCore; break; }
            if (!allowedPriority(priority)) { rc=badPriority; break; }
            if ((x1&3) || !e.accessible(x1,4,UC_PROT_EXEC) || sp<16 || (sp&15) ||
                !e.accessible(sp-16,16,UC_PROT_WRITE)) { rc=badAddress; break; }
            const auto handle=e.threads.nextHandle();
            if (!handle) { rc=exhausted; break; }
            if (e.otherPoolCharges()+e.heap.size+kPage>pjdv::GuestHeap::pool) { rc=exhausted; break; }
            const uint64_t tls=kTls+(handle-kMainThreadHandle)*kPage;
            if (!e.map(tls,kPage,0,0xc,3)) { rc=exhausted; break; }
            if (uc_mem_write(e.cpu,tls+0x110,&handle,sizeof(handle))!=UC_ERR_OK ||
                e.threads.create(e.cpu,x1,x2,sp,tls,priority,core)!=handle) {
                uc_mem_unmap(e.cpu,tls,kPage);
                e.ranges.pop_back(); e.resident-=kPage;
                rc=exhausted; break;
            }
            e.preferredCores[handle-kMainThreadHandle]=core;
            e.writeReg(UC_ARM64_REG_X1,handle); break;
        }
        case 0x09:
            if (!e.threads.lookup(uint32_t(arg))) rc=badHandle;
            else if (!e.threads.start(uint32_t(arg))) rc=badState;
            else uc_emu_stop(e.cpu);
            break;
        case 0x0a:
            e.sync.remove(e.threads.current().handle);
            e.threads.exitCurrent(); uc_emu_stop(e.cpu); return;
        case 0x0b:
            if (int64_t(arg)>=-2) { e.threads.sleepCurrent(int64_t(arg)); uc_emu_stop(e.cpu); }
            return;
        case 0x0c: case 0x25: {
            auto* t=e.threads.lookup(uint32_t(x1));
            if (!t) rc=badHandle;
            else e.writeReg(UC_ARM64_REG_X1,e.svc==0x0c?uint64_t(t->priority):t->id);
            break;
        }
        case 0x0d: {
            auto* t=e.threads.lookup(uint32_t(arg));
            auto p=int32_t(x1);
            if (!allowedPriority(p)) rc=badPriority;
            else if (!t) rc=badHandle;
            else { t->priority=p; uc_emu_stop(e.cpu); }
            break;
        }
        case 0x0e: {
            auto* t=e.threads.lookup(uint32_t(x2));
            if (!t) rc=badHandle;
            else {
                e.writeReg(UC_ARM64_REG_X1,uint32_t(e.preferredCores[t->handle-kMainThreadHandle]));
                e.writeReg(UC_ARM64_REG_X2,t->coreMask);
            }
            break;
        }
        case 0x0f: {
            auto* t=e.threads.lookup(uint32_t(arg));
            int preferred=int32_t(x1);
            uint64_t mask=x2;
            if (preferred==-2) { preferred=e.idealCore; mask=1ull<<preferred; }
            if (!t) { rc=badHandle; break; }
            if (preferred==-3) preferred=e.preferredCores[t->handle-kMainThreadHandle];
            if (mask&~uint64_t(e.coreMask)) rc=badCore;
            else if (!mask || (preferred!=-1 && (!allowedCore(preferred) || !(mask&(1ull<<preferred)))))
                rc=badCombination;
            else {
                e.preferredCores[t->handle-kMainThreadHandle]=preferred;
                t->coreMask=mask;
                if (preferred>=0) t->core=preferred;
                else if (!(mask&(1ull<<t->core))) t->core=__builtin_ctzll(mask);
                uc_emu_stop(e.cpu);
            }
            break;
        }
        case 0x10:
            e.writeReg(UC_ARM64_REG_X0,uint32_t(e.threads.current().core)); return;
        }
        e.writeReg(UC_ARM64_REG_X0,rc); return;
    }
    if (e.svc>=0x1a && e.svc<=0x1d) {
        SyncMemory memory{e};
        const uint64_t x1=e.reg(UC_ARM64_REG_X1),x2=e.reg(UC_ARM64_REG_X2);
        const auto current=e.threads.current().handle;
        const int64_t timeout=e.svc==0x1c ? int64_t(e.reg(UC_ARM64_REG_X3)) : -1;
        pjdv::GuestThreadSync::Result result;
        switch (e.svc) {
        case 0x1a: result=e.sync.lock(memory,current,uint32_t(arg),x1,uint32_t(x2)); break;
        case 0x1b: result=e.sync.unlock(memory,current,arg); break;
        case 0x1c: result=e.sync.wait(memory,current,arg,x1,uint32_t(x2),timeout); break;
        default:
            result=e.sync.signal(memory,arg,int32_t(x1));
            if (result.result) { e.stop(kFault); return; }
            ++e.threadCalls; return; // SignalProcessWideKey is void.
        }
        ++e.threadCalls; e.writeReg(UC_ARM64_REG_X0,result.result);
        if (result.parked) { e.threads.parkCurrent(timeout); uc_emu_stop(e.cpu); }
        return;
    }
    if (e.svc==0x29) {
        // Horizon returns this scalar in X1. The SDK wrapper stores it through
        // its saved pointer. RandomEntropy uses handle zero and one of four slots.
        const auto id=e.reg(UC_ARM64_REG_X1), handle=e.reg(UC_ARM64_REG_X2), sub=e.reg(UC_ARM64_REG_X3);
        e.infoId=int(id);
        if (id==11 && handle==0 && sub<e.entropy.size()) {
            ++e.infoCalls; e.writeReg(UC_ARM64_REG_X0,0); e.writeReg(UC_ARM64_REG_X1,e.entropy[sub]);
            return;
        }
        if (handle==0xffff8001 && sub==0) {
            uint64_t value=0;
            switch (id) {
            case 0: value=e.coreMask; break;
            case 1: value=e.priorityMask; break;
            case 2: value=kAlias; break;
            case 3: value=kAliasSize; break;
            case 4: value=kHeap; break;
            case 5: value=kHeapSize; break;
            case 6: case 21: value=pjdv::GuestHeap::pool; break;
            case 7: case 22: value=std::min(pjdv::GuestHeap::pool,e.otherPoolCharges()+e.heap.size); break;
            case 12: value=kBase; break;
            case 13: value=kLimit-kBase; break;
            case 14: value=kStack; break;
            case 15: value=kStackRegionSize; break;
            case 16: case 17: value=0; break; // No separately allocated process system-resource pool.
            case 18: value=0x0100f3100da46000ull; break;
            case 23: value=1; break;
            default: e.stop(kSvcStop); return;
            }
            ++e.infoCalls; e.writeReg(UC_ARM64_REG_X0,0); e.writeReg(UC_ARM64_REG_X1,value);
            return;
        }
    }
    if (e.svc==0x1f) { // Identify only the public service-manager port in the diagnostic.
        std::array<char,4> port{};
        const auto name=e.reg(UC_ARM64_REG_X1);
        e.needsServiceManager=e.accessible(name,port.size(),UC_PROT_READ) &&
            uc_mem_read(e.cpu,name,port.data(),port.size())==UC_ERR_OK &&
            port==std::array<char,4>{'s','m',':',0};
        const auto handle=e.needsServiceManager ? e.serviceManager.connect(port) : 0;
        if (handle) {
            ++e.ipcCalls; e.writeReg(UC_ARM64_REG_X0,0); e.writeReg(UC_ARM64_REG_X1,handle); return;
        }
    }
    if ((e.svc==0x13 || e.svc==0x14 || e.svc==0x16) && pjdv::GuestHidMemory::owns(uint32_t(arg))) {
        auto& hid=e.serviceManager.hid;
        const uint64_t addr=e.reg(UC_ARM64_REG_X1),size=e.reg(UC_ARM64_REG_X2);
        constexpr uint32_t badAddress=0xcc01,badSize=0xca01,badPerm=0xd801,badState=0xd401;
        uint32_t rc=0;
        if (!hid.valid(uint32_t(arg))) rc=pjdv::GuestEvents::invalidHandle;
        else if (e.svc==0x16) hid.close(uint32_t(arg));
        else if (addr%kPage || addr<kBase || addr>=kLimit) rc=badAddress;
        else if (size!=pjdv::GuestHidMemory::size || size>kLimit-addr) rc=badSize;
        else if (e.svc==0x13) {
            if (e.reg(UC_ARM64_REG_X3)!=UC_PROT_READ) rc=badPerm;
            for (const auto& r:e.ranges) if (r.lo<addr+size && addr<r.hi) rc=badState;
            if (!rc && uc_mem_map_ptr(e.cpu,addr,size,UC_PROT_READ,hid.data())!=UC_ERR_OK) rc=badState;
            if (!rc) e.ranges.push_back({addr,addr+size,addr+size,6,UC_PROT_READ});
        } else {
            auto it=std::find_if(e.ranges.begin(),e.ranges.end(),[&](const Range& r){
                return r.type==6 && r.lo==addr && r.hi==addr+size;
            });
            if (it==e.ranges.end() || uc_mem_unmap(e.cpu,addr,size)!=UC_ERR_OK) rc=badState;
            else e.ranges.erase(it);
        }
        ++e.mappingCalls; e.writeReg(UC_ARM64_REG_X0,rc); return;
    }
    if (e.svc==0x15) {
        const uint64_t addr=e.reg(UC_ARM64_REG_X1),size=e.reg(UC_ARM64_REG_X2);
        const uint32_t perm=uint32_t(e.reg(UC_ARM64_REG_X3));
        uint32_t rc=0,handle=0;
        if (addr%kPage) rc=0xcc01; // InvalidAddress
        else if (!size || size%kPage) rc=0xca01; // InvalidSize
        else if (size>UINT64_MAX-addr) rc=0xd401; // InvalidCurrentMemory
        else if (perm!=0 && perm!=1 && perm!=3) rc=0xd801; // InvalidNewMemoryPermission
        else {
            const bool writableData=std::any_of(e.ranges.begin(),e.ranges.end(),[&](const Range& r){
                return (r.type==kCodeData || r.type==kHeapData) && addr>=r.lo && addr<r.hi && size<=r.hi-addr;
            });
            if (!writableData || !e.accessible(addr,size,UC_PROT_READ|UC_PROT_WRITE) ||
                e.kernelLocked(addr,size) || e.cacheAttributes.overlaps(addr,size)) rc=0xd401; // InvalidCurrentMemory
            else {
                handle=e.serviceManager.transfers.create(addr,size,perm);
                if (!handle) rc=0x10801; // LimitReached
                else if (!protectResident(e,addr,size,perm)) {
                    e.serviceManager.transfers.close(handle);
                    releaseTransferPages(e);
                    e.stop(kEngine); return;
                }
            }
        }
        ++e.mappingCalls;
        e.writeReg(UC_ARM64_REG_X0,rc); e.writeReg(UC_ARM64_REG_X1,handle); return;
    }
    if (e.svc==0x16 && arg<=UINT32_MAX && e.serviceManager.transfers.close(uint32_t(arg))) {
        if (!releaseTransferPages(e)) return;
        ++e.mappingCalls; e.writeReg(UC_ARM64_REG_X0,0); return;
    }
    auto& events=e.serviceManager.events;
    if ((e.svc==0x11 || e.svc==0x12 || e.svc==0x16 || e.svc==0x17) &&
        pjdv::GuestEvents::isEventHandle(uint32_t(arg))) {
        const uint32_t handle=uint32_t(arg);
        uint32_t result=pjdv::GuestEvents::invalidHandle;
        if (e.svc==0x16 && events.close(handle)) result=0;
        if (e.svc==0x12 || e.svc==0x17) result=events.reset(handle,e.svc==0x17);
        ++e.threadCalls; e.writeReg(UC_ARM64_REG_X0,result); return;
    }
    if (e.svc==0x18) {
        std::array<uint32_t,64> handles{};
        const uint32_t count=uint32_t(e.reg(UC_ARM64_REG_X2));
        const uint64_t address=e.reg(UC_ARM64_REG_X1);
        if (count>handles.size()) { ++e.threadCalls; e.writeReg(UC_ARM64_REG_X0,pjdv::GuestEvents::outOfRange); return; }
        if (count && (!e.accessible(address,count*sizeof(uint32_t),UC_PROT_READ) ||
            uc_mem_read(e.cpu,address,handles.data(),count*sizeof(uint32_t))!=UC_ERR_OK)) {
            ++e.threadCalls; e.writeReg(UC_ARM64_REG_X0,pjdv::GuestEvents::invalidPointer); return;
        }
        uint32_t index=0;
        const auto state=e.threads.poll(handles.data(),count,events,index);
        if (state==pjdv::GuestThreads::Poll::Ready) {
            ++e.threadCalls; e.writeReg(UC_ARM64_REG_X0,0); e.writeReg(UC_ARM64_REG_X1,index); return;
        }
        if (state==pjdv::GuestThreads::Poll::Invalid ||
            (state==pjdv::GuestThreads::Poll::Pending && e.reg(UC_ARM64_REG_X3)==0)) {
            ++e.threadCalls;
            e.writeReg(UC_ARM64_REG_X0,state==pjdv::GuestThreads::Poll::Invalid ?
                pjdv::GuestEvents::invalidHandle : pjdv::GuestEvents::timedOut);
            return;
        }
        if (state==pjdv::GuestThreads::Poll::Pending) {
            e.threads.waitCurrent(handles.data(),count,int64_t(e.reg(UC_ARM64_REG_X3)),e.serviceManager.events);
            ++e.threadCalls; uc_emu_stop(e.cpu); return;
        }
        e.stop(kSvcStop); return;
    }
    if (e.svc==0x16 && arg<=UINT32_MAX && e.serviceManager.close(uint32_t(arg))) {
        if (!releaseTransferPages(e)) return;
        ++e.ipcCalls; e.writeReg(UC_ARM64_REG_X0,0); return;
    }
    if (e.svc==0x16 && e.threads.close(uint32_t(arg))) {
        ++e.threadCalls; e.writeReg(UC_ARM64_REG_X0,0); return;
    }
    if (e.svc==0x21 && arg<=UINT32_MAX) {
        pjdv::GuestServiceManager::Buffer buffer{};
        const uint64_t tls=e.reg(UC_ARM64_REG_TPIDRRO_EL0);
        if (tls!=e.threads.current().tls || !e.accessible(tls,buffer.size(),UC_PROT_READ|UC_PROT_WRITE) ||
            uc_mem_read(e.cpu,tls,buffer.data(),buffer.size())!=UC_ERR_OK) { e.stop(kFault); return; }
        auto reader=[](void* context,uint64_t address,uint8_t* destination,size_t size) {
            auto& guest=*static_cast<Engine*>(context);
            return guest.accessible(address,size,UC_PROT_READ) &&
                uc_mem_read(guest.cpu,address,destination,size)==UC_ERR_OK;
        };
        const auto canWrite=[](void* ctx,uint64_t addr,uint64_t size) {
            return static_cast<Engine*>(ctx)->accessible(addr,size,UC_PROT_WRITE);
        };
        const auto write=[](void* ctx,uint64_t addr,const uint8_t* bytes,size_t size) {
            auto& g=*static_cast<Engine*>(ctx);
            if (!g.accessible(addr,size,UC_PROT_WRITE)) return false;
            while (size) {
                size_t chunk=std::min<size_t>(size,kPage-(addr%kPage));
                auto rc=uc_mem_write(g.cpu,addr,bytes,chunk);
                if (rc==UC_ERR_WRITE_UNMAPPED && invalidMemory(g.cpu,UC_MEM_WRITE_UNMAPPED,addr,int(chunk),0,&g))
                    rc=uc_mem_write(g.cpu,addr,bytes,chunk);
                if (rc!=UC_ERR_OK) return false;
                addr+=chunk; bytes+=chunk; size-=chunk;
            }
            return true;
        };
        const auto reply=e.serviceManager.request(uint32_t(arg),buffer,&e,reader,{canWrite,write});
#ifdef __ANDROID__
        const auto& wire=e.serviceManager.lastMessage;
        e.recentIpc[e.ipcSequence++%e.recentIpc.size()]={e.instructions,uint32_t(e.threads.current().id),wire.kind,
            wire.cmifCommand>=0 ? wire.cmifCommand : int32_t(reply.command),reply.status};
#endif
        if (!releaseTransferPages(e)) return;
        e.ipcCommand=int32_t(reply.command);
        switch (reply.status) {
        case pjdv::SmStatus::Replied:
            if (uc_mem_write(e.cpu,tls,buffer.data(),buffer.size())!=UC_ERR_OK) { e.stop(kFault); return; }
            ++e.ipcCalls; e.writeReg(UC_ARM64_REG_X0,0); return;
        case pjdv::SmStatus::SessionClosed:
            ++e.ipcCalls; e.writeReg(UC_ARM64_REG_X0,pjdv::kSmSessionClosed); return;
        case pjdv::SmStatus::ServiceUnavailable:
            for (size_t i=0;i<8;++i) e.requestedService|=uint64_t(uint8_t(reply.service[i]))<<(i*8);
            e.stop(kIpcService); return;
        case pjdv::SmStatus::UnsupportedRequest: e.stop(kIpcRequest); return;
        case pjdv::SmStatus::InvalidMessage: e.stop(kIpcMessage); return;
        case pjdv::SmStatus::InvalidHandle: e.stop(kSvcStop); return;
        }
    }
    e.stop(kSvcStop);
}
}

#define JAVA(name) Java_org_pjdv_android_GuestBootstrap_##name
extern "C" JNIEXPORT void JNICALL JAVA(attachSaveRoot)(JNIEnv* env,jclass,jlong h,jint fd,jboolean temporary) {
    auto& sm=reinterpret_cast<Engine*>(h)->serviceManager;
    if (!sm.attachSaveRoot(fd,temporary==JNI_TRUE)) error(env,"Invalid private save directory");
}
extern "C" JNIEXPORT void JNICALL JAVA(setLanguage)(JNIEnv*,jclass,jlong h,jint id) {
    using Language=pjdv::GuestServiceManager::Language;
    reinterpret_cast<Engine*>(h)->serviceManager.preferredLanguage =
        id==1?Language::SimplifiedChinese:id==2?Language::TraditionalChinese:Language::Japanese;
}
extern "C" JNIEXPORT void JNICALL JAVA(setLocalUser)(JNIEnv*,jclass,jlong h,jlong high,jlong low) {
    auto& sm=reinterpret_cast<Engine*>(h)->serviceManager;
    sm.localUser={uint64_t(low),uint64_t(high)};
}
extern "C" JNIEXPORT void JNICALL JAVA(setServiceAccess)(JNIEnv* env,jclass,jlong h,jobjectArray names) {
    auto& sm=reinterpret_cast<Engine*>(h)->serviceManager;
    auto n=env->GetArrayLength(names);
    if (n>2048) { error(env,"Invalid service list"); return; }
    for (jsize i=0;i<n;++i) {
        auto name=static_cast<jstring>(env->GetObjectArrayElement(names,i));
        if (!name || env->GetStringUTFLength(name)<1 || env->GetStringUTFLength(name)>8) {
            error(env,"Invalid service name"); return;
        }
        const char* chars=env->GetStringUTFChars(name,nullptr);
        if (!chars) return;
        sm.serviceClients.emplace_back(chars);
        env->ReleaseStringUTFChars(name,chars);
        env->DeleteLocalRef(name);
    }
    sm.enforceServiceClients=true;
}
extern "C" JNIEXPORT jlong JNICALL JAVA(openEngine)(JNIEnv* env,jclass,jint stackBytes,jint priority,jint idealCore,jint romFsFd,jint coreMask,jlong priorityMask) {
    if (priority<0 || priority>63 || idealCore<0 || idealCore>3 || (coreMask&~15) || !(coreMask&(1<<idealCore)) || !(uint64_t(priorityMask)&(uint64_t(1)<<priority)) || stackBytes<4096 || stackBytes>(64<<20) || stackBytes%4096!=0) {
        error(env,"Invalid guest main-thread configuration"); return 0;
    }
    auto e=std::make_unique<Engine>(); e->stackBytes=stackBytes; e->priority=priority; e->idealCore=idealCore;
    e->coreMask=uint32_t(coreMask); e->priorityMask=uint64_t(priorityMask);
    if (romFsFd < -1 || (romFsFd >= 0 && !e->serviceManager.romFs.attach(romFsFd))) {
        error(env,"Invalid read-only RomFS descriptor"); return 0;
    }
    arc4random_buf(e->entropy.data(),sizeof(e->entropy));
    if (uc_open(UC_ARCH_ARM64,UC_MODE_ARM,&e->cpu)!=UC_ERR_OK ||
        !e->map(kStack,e->stackBytes,0,0xb,3) || !e->map(kTls,kPage,0,0xc,3)) {
        error(env,"Unable to initialize guest CPU"); return 0;
    }
    return reinterpret_cast<jlong>(e.release());
}
extern "C" JNIEXPORT void JNICALL JAVA(closeEngine)(JNIEnv*,jclass,jlong h) {
    auto* e=reinterpret_cast<Engine*>(h);
#ifdef __ANDROID__
    if (e && e->graphicsRun) pjdvEndGuestOutput(e->graphicsSession,e->graphicsRun);
#endif
    delete e;
}
static bool watchNvn(Engine& e, uint64_t address);
static void nvnCall(uc_engine*, uint64_t pc, uint32_t, void* opaque) {
    auto& e = *static_cast<Engine*>(opaque);
    pjdv::GuestNvnDispatch::Args args{};
    for (size_t i=0; i<args.size(); ++i) args[i]=e.reg(UC_ARM64_REG_X0+int(i));
    if(e.nvn.samplerFloatArgs(pc)) {
        args[6]=e.reg(UC_ARM64_REG_S0);args[7]=e.reg(UC_ARM64_REG_S1);
    }
    e.nvn.call(e.threads.current().id,pc,e.reg(UC_ARM64_REG_SP),e.reg(UC_ARM64_REG_LR),args,
        [&](uint64_t at,void* out,size_t n) {
            return e.accessible(at,n,UC_PROT_READ) && uc_mem_read(e.cpu,at,out,n)==UC_ERR_OK;
        },[&](uint64_t at){return watchNvn(e,at);},[&](const pjdv::GuestNvnDispatch::Present& p) {
#ifdef __ANDROID__
            if(e.graphicsRun) {
                if(e.serviceManager.viLayer.configured()){
                    e.viDisplay.observe(p,e.nvn.sprites.windowBacking(p.texture),e.serviceManager.viLayer.latestSequence());
                } else if(p.clear)pjdvGuestOutputClear(e.graphicsSession,e.graphicsRun,p.window,p.texture,p.index,p.clear->data());
                else pjdvGuestOutputPresent(e.graphicsSession,e.graphicsRun,p.window,p.texture,p.index);
            }
#else
            (void)p;
#endif
        },e.shaderFingerprint);
}

static bool watchNvn(Engine& e,uint64_t address) {
    if (e.nvnWatches.count(address)) return true;
    if (e.nvnWatches.size()>=1024 || !e.accessible(address,4,UC_PROT_EXEC)) return false;
    uc_hook hook{};
    if (uc_hook_add(e.cpu,&hook,UC_HOOK_CODE,reinterpret_cast<void*>(nvnCall),&e,address,address)!=UC_ERR_OK)
        return false;
    e.nvnWatches.emplace(address);
    return true;
}

extern "C" JNIEXPORT void JNICALL JAVA(attachOutput)(JNIEnv*,jclass,jlong handle,jlong session) {
#ifdef __ANDROID__
    auto& e=*reinterpret_cast<Engine*>(handle);
    if (session>0 && !e.graphicsRun) {
        e.graphicsSession=uint64_t(session);
        e.graphicsRun=pjdvBeginGuestOutput(e.graphicsSession);
        e.nvn.viSequence=[&e]{return e.serviceManager.viLayer.latestSequence();};
        e.nvn.sprites.wantsOutput=[&e](uint64_t texture){return e.nvn.acquiredIndex(texture).has_value();};
        e.nvn.sprites.stageIsolated=[&e](std::shared_ptr<const pjdv::GuestSpriteGeometry::Sample> sample){
            auto index=e.nvn.acquiredIndex(sample->colorTarget);
            return index && pjdv::pjdvStageSpriteDraw(e.graphicsSession,e.graphicsRun,*index,std::move(sample));
        };
    }
#else
    (void)handle; (void)session;
#endif
}

extern "C" JNIEXPORT void JNICALL JAVA(observeEntry)(JNIEnv* env,jclass,jlong h,jint image,jint kind,jlong offset) {
    auto& e=*reinterpret_cast<Engine*>(h);
    if (image<0 || size_t(image)>=e.images.size() || kind<0 || size_t(kind)>=e.entryHits.size() || offset<0) {
        error(env,"Invalid guest entry observation"); return;
    }
    const auto& m=e.images[image];
    if (uint64_t(offset)>=m.end-m.base) return;
    const uint64_t addr=m.base+uint64_t(offset);
    if (!e.accessible(addr,4,UC_PROT_EXEC)) return;
    auto hit=+[](uc_engine*,uint64_t,uint32_t,void* count){ ++*static_cast<uint64_t*>(count); };
    uc_hook hook;
    if (uc_hook_add(e.cpu,&hook,UC_HOOK_CODE,reinterpret_cast<void*>(hit),&e.entryHits[kind],addr,addr)!=UC_ERR_OK) {
        error(env,"Unable to observe guest entry"); return;
    }
    e.entryMask|=1u<<kind;
    if (kind==1) e.nvn.bootstrap(addr,[&](uint64_t at){return watchNvn(e,at);});
}
extern "C" JNIEXPORT jbyteArray JNICALL JAVA(inflate)(JNIEnv* env,jclass,jbyteArray input,jint size) {
    if (size<1 || size>48*1024*1024) { error(env,"Invalid decoded size"); return nullptr; }
    auto output=env->NewByteArray(size);
    if (!output) return nullptr;
    auto in=env->GetByteArrayElements(input,nullptr);
    if (!in) return nullptr;
    auto dst=env->GetByteArrayElements(output,nullptr);
    if (!dst) { env->ReleaseByteArrayElements(input,in,JNI_ABORT); return nullptr; }
    auto n=LZ4_decompress_safe(reinterpret_cast<const char*>(in),reinterpret_cast<char*>(dst),env->GetArrayLength(input),size);
    env->ReleaseByteArrayElements(input,in,JNI_ABORT);
    env->ReleaseByteArrayElements(output,dst,n==size?0:JNI_ABORT);
    if (n!=size) { error(env,"Invalid LZ4 data"); return nullptr; }
    return output;
}
extern "C" JNIEXPORT void JNICALL JAVA(mapSegment)(JNIEnv* env,jclass,jlong h,jint image,jint segment,
                                                    jlong rva,jlong zeroFill,jbyteArray raw) {
    auto& e=*reinterpret_cast<Engine*>(h);
    if (segment==0 && int(e.images.size())==image) {
        uint64_t base=e.images.empty()?kBase:e.images.back().end;
        e.images.push_back({base,base});
    }
    if (image!=int(e.images.size())-1 || segment<0 || segment>2) { error(env,"Invalid module order"); return; }
    auto& m=e.images.back();
    auto length=env->GetArrayLength(raw);
    static constexpr uint32_t permissions[]={5,1,3};
    const uint64_t address=m.base+uint64_t(rva);
    if (address>=kAlias || pages(length+uint64_t(zeroFill))>kAlias-address ||
        !e.map(address,length,zeroFill,segment==2?kCodeData:kCode,permissions[segment])) {
        error(env,"Invalid guest layout or memory budget exceeded"); return;
    }
    auto bytes=env->GetByteArrayElements(raw,nullptr);
    if (!bytes) return;
    auto status=uc_mem_write(e.cpu,address,bytes,length);
    env->ReleaseByteArrayElements(raw,bytes,JNI_ABORT);
    if (status!=UC_ERR_OK) { error(env,"Unable to initialize guest segment"); return; }
    m.end=address+pages(length+uint64_t(zeroFill));
}
extern "C" JNIEXPORT jlongArray JNICALL JAVA(execute)(JNIEnv* env,jclass type,jlong h,jobject control) {
    auto& e=*reinterpret_cast<Engine*>(h);
    const auto fingerprint=env->GetStaticMethodID(type,"shaderControlId","([B)J");
    if (!fingerprint) return nullptr;
    e.shaderFingerprint=[env,type,fingerprint](const void* data,size_t n)->uint64_t {
        // Called only on this execute() JNI thread, while resolving a verified shader program pair.
        if (env->ExceptionCheck()) return 0;
        jbyteArray bytes=env->NewByteArray(jsize(n));
        if (!bytes) return 0;
        env->SetByteArrayRegion(bytes,0,jsize(n),static_cast<const jbyte*>(data));
        jlong value=env->ExceptionCheck()?0:env->CallStaticLongMethod(type,fingerprint,bytes);
        env->DeleteLocalRef(bytes);
        return uint64_t(value);
    };
    if (!e.threads.initialize(e.cpu,kBase,kStack+e.stackBytes,kTls,e.priority,e.idealCore)) {
        error(env,"Unable to allocate guest thread context"); return nullptr;
    }
    e.preferredCores[0]=e.idealCore;
    e.threads.onParkTimeout=[&e](uint32_t handle){e.sync.remove(handle);};
    auto mainHandle=e.threads.current().handle;
    if (uc_mem_write(e.cpu,kTls+0x110,&mainHandle,sizeof(mainHandle))!=UC_ERR_OK) {
        error(env,"Unable to initialize main thread TLS"); return nullptr;
    }
    uc_hook a,b,c,counterHook;
    if (uc_hook_add(e.cpu,&a,UC_HOOK_CODE,reinterpret_cast<void*>(code),&e,1,0)!=UC_ERR_OK ||
        uc_hook_add(e.cpu,&b,UC_HOOK_INTR,reinterpret_cast<void*>(interrupt),&e,1,0)!=UC_ERR_OK ||
        uc_hook_add(e.cpu,&c,UC_HOOK_MEM_INVALID,reinterpret_cast<void*>(invalidMemory),&e,1,0)!=UC_ERR_OK ||
        uc_hook_add(e.cpu,&counterHook,UC_HOOK_INSN,reinterpret_cast<void*>(readGuestCounter),nullptr,1,0,
                    UC_ARM64_INS_MRS)!=UC_ERR_OK) {
        error(env,"Unable to install guest CPU observers"); return nullptr;
    }
    using Clock=std::chrono::steady_clock;
    auto deadline=Clock::now()+std::chrono::seconds(20);
    jmethodID state=nullptr, awaitForeground=nullptr, sampleButtons=nullptr, sampleTouches=nullptr;
    jmethodID sampleDisplay=nullptr, awaitDisplay=nullptr;
    jlong lastDisplay=0;
    jintArray contacts=nullptr;
    auto previousHid=Clock::now();
    constexpr auto hidInterval=std::chrono::milliseconds(8);
    if (control) {
        auto type=env->GetObjectClass(control);
        if (!type) return nullptr;
        state=env->GetMethodID(type,"state","()I");
        awaitForeground=env->GetMethodID(type,"awaitForeground","()I");
        sampleButtons=env->GetMethodID(type,"sampleNpadButtons","()J");
        sampleTouches=env->GetMethodID(type,"sampleNpadTouches","([I)I");
        sampleDisplay=env->GetMethodID(type,"sampleDisplayTick","()J");
        awaitDisplay=env->GetMethodID(type,"awaitDisplayChange","(JI)V");
        env->DeleteLocalRef(type);
        if (!sampleDisplay || !awaitDisplay || !state || !awaitForeground || !sampleButtons || !sampleTouches) return nullptr;
        contacts=env->NewIntArray(48);
        if (!contacts) return nullptr;
    }
    while (e.reason<0) {
#ifdef __ANDROID__
        if(e.graphicsRun){
            const auto before=e.viDisplay.completed;
            e.viDisplay.pump(e.serviceManager.viLayer,[&](uint32_t id,uint32_t threshold){
                return e.serviceManager.fenceReached(id,threshold);
            },[&](const auto& p,const GuestDisplayReceipt& done){
                return pjdvPresentGuestViOutput(e.graphicsSession,e.graphicsRun,p.window,p.texture,p.index,
                                                p.clear?p.clear->data():nullptr,done);
            });
            if(!before && e.viDisplay.completed)
                __android_log_print(ANDROID_LOG_INFO,"PJDVGuestGPU","firstViWindowReadCompleted=1");
        }
#endif
        if (control) {
            jint current=env->CallIntMethod(control,state);
            if (env->ExceptionCheck()) return nullptr;
            if (current==1) {
                const auto paused=Clock::now();
                current=env->CallIntMethod(control,awaitForeground);
                if (env->ExceptionCheck()) return nullptr;
                deadline+=Clock::now()-paused; previousHid=Clock::now();
            }
            if (current==2) { e.reason=12; break; }
        }
        const bool displayActive=control && e.serviceManager.needsDisplayTicks();
        if (displayActive) {
            auto stamp=env->CallLongMethod(control,sampleDisplay);
            if (env->ExceptionCheck()) return nullptr;
            if (stamp>lastDisplay) { lastDisplay=stamp; e.serviceManager.onDisplayTick(); }
        }
        const auto now=Clock::now();
        auto& hid=e.serviceManager.hid;
        if (hid.data() && now-previousHid>=hidInterval) {
            uint64_t ns=std::chrono::duration_cast<std::chrono::nanoseconds>(now-previousHid).count();
            previousHid=now;
            if (hid.npadActive) {
                const auto buttons=control?env->CallLongMethod(control,sampleButtons):0;
                if (env->ExceptionCheck()) return nullptr;
                pjdv::GuestNpad::update(hid.data(),hid.size,buttons,hid.supportedStyles,hid.supportedSlots);
            }
            if (hid.touchActive) {
                const int count=control?env->CallIntMethod(control,sampleTouches,contacts):0;
                if (env->ExceptionCheck()) return nullptr;
                std::array<int32_t,48> values{};
                if (count<0 || count>16) { e.reason=kEngine; break; }
                if (count) {
                    env->GetIntArrayRegion(contacts,0,count*3,values.data());
                    if (env->ExceptionCheck()) return nullptr;
                }
                if (!pjdv::GuestNpad::updateTouch(hid.data(),hid.size,values.data(),size_t(count),ns)) {
                    e.reason=kEngine; break;
                }
            }
        }
        // A foreground game that reached nnMain keeps its CPU, files and GPU session alive.
        // Headless QA and pre-main boot still have a bounded diagnostic window.
        bool play=control && e.entryHits[0]>0;
        if (!play && e.instructions>=kMaxInstructions) { e.reason=kCount; break; }
        auto remaining=std::chrono::duration_cast<std::chrono::microseconds>(deadline-Clock::now()).count();
        if (!play && remaining<=0) { e.reason=kTime; break; }
        e.threads.update();
        int next=e.threads.choose();
        if (next<0) {
            auto wake=e.threads.nextWake();
            if (displayActive) {
                const auto limit=Clock::now()+std::chrono::milliseconds(50);
                const auto delay=std::chrono::ceil<std::chrono::milliseconds>(std::min(wake,limit)-Clock::now()).count();
                if (delay>0) env->CallVoidMethod(control,awaitDisplay,lastDisplay,jint(delay));
                if (env->ExceptionCheck()) return nullptr;
                continue;
            }
            if (wake==Clock::time_point::max()) { e.reason=11; break; }
            if (control) wake=std::min(wake,Clock::now()+std::chrono::milliseconds(50));
            std::this_thread::sleep_until(play ? wake : std::min(wake,deadline));
            continue;
        }
        if (!e.threads.resume(e.cpu,size_t(next))) { e.reason=kEngine; break; }
        uint64_t pc=e.reg(UC_ARM64_REG_PC);
        uint64_t quantum=play ? 1048576 : kMaxInstructions-e.instructions;
        if (control) quantum=std::min<uint64_t>(quantum,1048576);
        if (e.threads.size()>1) quantum=std::min<uint64_t>(quantum,65536);
        const auto timeout=play ? 0 : uint64_t(remaining);
        const auto status=uc_emu_start(e.cpu,pc,0,timeout,quantum);
        if (e.reason>=0) break;
        if (e.reg(UC_ARM64_REG_PC)==0) { e.reason=e.reportedMissingSymbol?kUnresolved:kFault; break; }
        if (status!=UC_ERR_OK || !e.threads.save(e.cpu)) { e.reason=kEngine; break; }
    }
#ifdef __ANDROID__
    // Preserve the last few service transitions on a boot failure without recording
    // IPC payloads, file names, profile identifiers, or game resource data.
    if (e.serviceManager.lastNvIoctl.opcode && e.reason!=12) {
        const auto& cmd=e.serviceManager.lastNvIoctl;
        __android_log_print(ANDROID_LOG_INFO,"PJDVGuest","lastNvIoctl=0x%x nvDevice=%d input=%llu output=%llu",
            cmd.opcode,int(cmd.device),static_cast<unsigned long long>(cmd.input),static_cast<unsigned long long>(cmd.output));
    }
    if (e.reason==kFault && e.faultSize>0)
        __android_log_print(ANDROID_LOG_INFO,"PJDVGuest","lastMemoryAccess=%d guestAddress=0x%llx length=%d",
            int(e.faultAccess),static_cast<unsigned long long>(e.faultAddress),e.faultSize);
    if (e.reason!=12 && !e.nvn.counts.matchedWindowPresents) {
        const uint64_t count=std::min<uint64_t>(e.ipcSequence,e.recentIpc.size());
        for (uint64_t i=e.ipcSequence-count;i<e.ipcSequence;++i) {
            const auto& v=e.recentIpc[i%e.recentIpc.size()];
            __android_log_print(ANDROID_LOG_INFO,"PJDVGuest","bootIpc=%llu instructions=%llu thread=%u kind=%u cmd=%d status=%d",
                static_cast<unsigned long long>(i),static_cast<unsigned long long>(v.instructions),v.thread,v.kind,v.command,int(v.status));
        }
    }
#endif
    int index=-1; uint64_t at=0;
    for (size_t i=0;i<e.images.size();++i) {
        const auto& m=e.images[i];
        if (m.base<=e.lastPc && e.lastPc<m.end) { index=i; at=e.lastPc-m.base; break; }
    }
    uint32_t spriteKinds=0;
    for (size_t i=0;i<e.nvn.sprites.firstSubmitted.size();++i)
        if (e.nvn.sprites.firstSubmitted[i]) spriteKinds|=1u<<i;
    e.shaderFingerprint={};
    if (env->ExceptionCheck())return nullptr;
    std::array<jlong,41> values{e.reason,jlong(e.instructions),jlong(e.lastPc),e.svc,jlong(e.queries+e.debug+e.infoCalls+e.threadCalls+e.ipcCalls+e.mappingCalls+e.processCalls),
                                index,jlong(at),jlong(e.queries),jlong(e.debug),jlong(e.bulkZeroBytes),jlong(e.infoCalls),e.infoId,e.needsServiceManager?1:0,jlong(e.ipcCalls),e.ipcCommand,jlong(e.requestedService),jlong(e.serviceManager.logPackets()),
                                e.entryMask,jlong(e.entryHits[0]),jlong(e.entryHits[1]),jlong(e.nvn.counts.resolved),
                                jlong(e.nvn.counts.devices),jlong(e.nvn.counts.windows),jlong(e.nvn.counts.acquires),
                                jlong(e.nvn.counts.submits),jlong(e.nvn.counts.presentCalls),jlong(e.nvn.counts.matchedWindowPresents),
                                jlong(e.threads.size()),jlong(e.threads.current().id),jlong(e.nvn.sprites.recognizedPrograms),
                                jlong(e.nvn.sprites.indexedDraws),jlong(spriteKinds),jlong(e.serviceManager.openedResourceFiles),
                                jlong(e.serviceManager.storage.requests),jlong(e.serviceManager.storage.bytes),
                                e.serviceManager.lastMessage.type,e.serviceManager.lastMessage.descriptors,
                                e.serviceManager.lastMessage.kind,e.serviceManager.lastMessage.cmifCommand,
                                jlong(e.serviceManager.reportedTerminateResult()),jlong(e.breakReason)};
    auto out=env->NewLongArray(values.size());
    if (out) env->SetLongArrayRegion(out,0,values.size(),values.data());
    return out;
}
