#include "../../app/src/main/cpp/GuestThreadSync.hpp"
#include <cassert>
#include <map>
#include <vector>

using Sync = pjdv::GuestThreadSync;
constexpr uint64_t lockA=0x1000, lockB=0x1010, cv=0x1020;
constexpr uint32_t a=0x100,b=0x101,c=0x102,d=0x103;
struct Host {
    std::map<uint64_t,uint32_t> words{{lockA,0},{lockB,0},{cv,0}};
    std::map<uint32_t,int> priorities{{a,40},{b,30},{c,10},{d,30}};
    std::vector<std::pair<uint32_t,uint32_t>> resumed;
    bool readWord(uint64_t addr,uint32_t& word) const {
        auto it=words.find(addr);
        if(it==words.end()) return false;
        word=it->second; return true;
    }
    bool writeWord(uint64_t addr,uint32_t value) {
        auto it=words.find(addr);
        if(it==words.end()) return false;
        it->second=value; return true;
    }
    int priority(uint32_t thread) const {
        auto it=priorities.find(thread); return it==priorities.end() ? -1 : it->second;
    }
    void wake(uint32_t h,uint32_t rc) { resumed.emplace_back(h,rc); }
};

int main() {
    Host h; Sync q;
    const uint32_t W=Sync::waitMask;
    h.words[lockA]=a|W;
    assert(q.lock(h,b,a,lockA,b).parked);
    assert(q.lock(h,c,a,lockA,c).parked);
    assert(q.lock(h,d,a,lockA,d).parked);
    assert(h.resumed.empty());
    assert(q.unlock(h,a,lockA).result==0 && h.words[lockA]==(c|W));
    assert(q.unlock(h,c,lockA).result==0 && h.words[lockA]==(b|W));
    assert(q.unlock(h,b,lockA).result==0 && h.words[lockA]==d);
    assert(q.unlock(h,d,lockA).result==0 && h.words[lockA]==0);
    assert((h.resumed==std::vector<std::pair<uint32_t,uint32_t>>{{c,0},{b,0},{d,0}}));
    assert(!q.lock(h,b,a,lockA,b).parked); // Owner changed before arbitration.
    h.words[lockA]=a; h.words[lockB]=c;
    assert(q.wait(h,a,lockA,cv,a,-1).parked && h.words[cv]==1 && h.words[lockA]==0);
    assert(q.wait(h,c,lockB,cv,c,-1).parked && h.words[lockB]==0);
    assert(q.signal(h,cv,1).result==0 && h.words[cv]==1 && h.words[lockB]==c);
    assert(h.resumed.back().first==c);
    h.words[lockA]=b;
    size_t before=h.resumed.size();
    assert(q.signal(h,cv,-1).result==0 && h.words[cv]==0 && h.words[lockA]==(b|W));
    assert(h.resumed.size()==before);
    assert(q.unlock(h,b,lockA).result==0 && h.words[lockA]==a && h.resumed.back().first==a);
    assert(q.wait(h,a,lockA,cv,a,0).result==Sync::timedOut && h.words[lockA]==0);
    assert(q.signal(h,cv,1).result==0 && h.words[cv]==0);
    h.words[lockA]=a;
    assert(q.wait(h,a,lockA,cv,a,1000).parked);
    q.remove(a); // Scheduler's real timeout/cancellation callback.
    before=h.resumed.size();
    assert(q.signal(h,cv,0).result==0 && h.resumed.size()==before && h.words[lockA]==0);
    // A timed waiter might already have been signaled and transferred to the mutex queue.
    h.words[lockA]=a; assert(q.wait(h,a,lockA,cv,a,1000).parked);
    h.words[lockA]=d; assert(q.signal(h,cv,1).result==0 && h.words[lockA]==(d|W));
    q.remove(a);
    assert(q.unlock(h,d,lockA).result==0 && h.words[lockA]==0 && h.resumed.size()==before);
    h.words[lockA]=a|W;
    assert(q.lock(h,b,a,lockA,b).parked);
    assert(q.wait(h,a,lockA,cv,a,-1).parked && h.words[lockA]==b && h.resumed.back().first==b);
    assert(q.unlock(h,b,lockA).result==0); assert(q.signal(h,cv,1).result==0 && h.words[lockA]==a);
    assert(q.unlock(h,a,lockA).result==0);
    assert(q.wait(h,a,lockA+1,cv,a,100).result==Sync::badAddress);
    assert(q.lock(h,b,a,0xeeee0000,b).result==Sync::badMemory);
    assert(q.unlock(h,b,lockA).result==Sync::badState);
    h.words[lockA]=998|W;
    assert(q.lock(h,a,998,lockA,a).result==Sync::badHandle);
    assert(q.signal(h,0x2000,0).result==Sync::badMemory);
}
