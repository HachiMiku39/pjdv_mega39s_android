#pragma once
#include <array>
#include <cstddef>
#include <cstdint>

namespace pjdv {

// Per-process Horizon mutex and condition wait queues for a cooperative guest
// scheduler. Call only between guest instructions on the scheduler's thread.
// Host provides checked readWord/writeWord, priority(handle) and wake(handle,rc).
// The scheduler owns deadlines; remove(handle) before timeout, cancel or exit.
class GuestThreadSync {
public:
    struct Result { uint32_t result; bool parked = false; };
    static constexpr uint32_t waitMask = 0x40000000;
    static constexpr uint32_t timedOut = 0xea01, badHandle = 0xe401, badMemory = 0xd401,
                              badAddress = 0xcc01, badState = 0xfa01, outOfResource = 0xce01;

    template<class Host>
    Result lock(Host& h, uint32_t current, uint32_t owner, uint64_t mutex, uint32_t tag) {
        uint32_t word;
        if (!aligned(mutex)) return {badAddress};
        if (!h.readWord(mutex,word)) return {badMemory};
        if (word != (owner | waitMask)) return {0}; // Race resolved before the slow path.
        if (!validOwner(h,owner) || current != tag || !validOwner(h,current)) return {badHandle};
        if (current == owner || find(current)) return {badState};
        auto* slot = empty();
        if (!slot) return {outOfResource};
        *slot = {current,owner,mutex,0,++sequence};
        return {0,true};
    }

    template<class Host>
    Result unlock(Host& h, uint32_t current, uint64_t mutex) {
        uint32_t value;
        if (!aligned(mutex)) return {badAddress};
        if (!h.readWord(mutex,value)) return {badMemory};
        if ((value & ~waitMask) != current) return {badState};
        return transfer(h,current,mutex);
    }

    template<class Host>
    Result wait(Host& h, uint32_t current, uint64_t mutex, uint64_t key, uint32_t tag, int64_t timeoutNs) {
        if (!aligned(mutex) || !aligned(key) || mutex==key) return {badAddress};
        if (current != tag || !validOwner(h,current)) return {badHandle};
        if (find(current)) return {badState};
        auto* slot = empty();
        if (timeoutNs != 0 && !slot) return {outOfResource};
        uint32_t value, previous;
        if (!h.readWord(mutex,value) || !h.readWord(key,previous)) return {badMemory};
        if ((value & ~waitMask) != current) return {badState};
        if (!h.writeWord(key,1)) return {badMemory};
        const Result released = transfer(h,current,mutex);
        if (released.result) {
            h.writeWord(key,previous);
            return released;
        }
        // A timed-out caller reacquires the mutex in guest userspace.
        if (!timeoutNs) return {timedOut};
        *slot = {current,0,mutex,key,++sequence};
        return {0,true};
    }

    template<class Host>
    Result signal(Host& h, uint64_t key, int32_t count) {
        if (!aligned(key)) return {badAddress};
        while (auto* slot = first(h,[&](const Waiter& w){ return w.key==key; })) {
            uint32_t word;
            if (!h.readWord(slot->mutex,word)) {
                finish(h,*slot,badMemory);
            } else if (word == 0) {
                bool written = h.writeWord(slot->mutex,slot->thread);
                finish(h,*slot,written ? 0 : badMemory);
            } else {
                const uint32_t owner = word & ~waitMask;
                if (!validOwner(h,owner) || owner == slot->thread) finish(h,*slot,badState);
                else if (!h.writeWord(slot->mutex,word | waitMask)) finish(h,*slot,badMemory);
                else {
                    // The condition was signaled, but this thread cannot run
                    // until mutex ownership has actually transferred to it.
                    slot->owner = owner;
                    slot->key = 0;
                    slot->order = ++sequence;
                }
            }
            if (count>0 && --count==0) break;
        }
        for (const auto& w : queue) if (w.thread && w.key==key) return {0};
        return {h.writeWord(key,0) ? 0 : badMemory};
    }

    // Kernel cancellation removes the wait registration. The guest's next
    // arbitration/signal can clear the now-conservative user-space waiter bit.
    void remove(uint32_t thread) {
        if (auto* item=find(thread)) *item={};
    }

private:
    struct Waiter {
        uint32_t thread = 0, owner = 0;
        uint64_t mutex = 0, key = 0, order = 0;
    };
    std::array<Waiter,64> queue{};
    uint64_t sequence = 0;

    static bool aligned(uint64_t addr) { return addr && (addr & 3u)==0; }
    template<class Host> static bool validOwner(Host& h,uint32_t handle) {
        return handle && !(handle & waitMask) && h.priority(handle)>=0;
    }
    Waiter* find(uint32_t thread) {
        if (thread) for (auto& w : queue) if (w.thread==thread) return &w;
        return nullptr;
    }
    Waiter* empty() {
        for (auto& w : queue) if (!w.thread) return &w;
        return nullptr;
    }
    template<class Host,class Filter>
    Waiter* first(Host& h,Filter matches) {
        Waiter* best=nullptr;
        int bestPriority=0;
        for (auto& w : queue) {
            if (!w.thread || !matches(w)) continue;
            int p=h.priority(w.thread);
            if (!best || p<bestPriority || (p==bestPriority && w.order<best->order)) {
                best=&w; bestPriority=p;
            }
        }
        return best;
    }
    template<class Host> static void finish(Host& h,Waiter& item,uint32_t rc) {
        uint32_t thread=item.thread;
        item={};
        h.wake(thread,rc);
    }
    template<class Host> Result transfer(Host& h,uint32_t current,uint64_t mutex) {
        const auto blocked=[&](const Waiter& w){return w.key==0 && w.mutex==mutex && w.owner==current;};
        auto* next=first(h,blocked);
        uint32_t newOwner = next ? next->thread : 0;
        bool more=false;
        for (const auto& w : queue)
            if (w.thread && &w!=next && blocked(w)) { more=true; break; }
        if (!h.writeWord(mutex,newOwner | (more ? waitMask : 0))) return {badMemory};
        if (more) for (auto& w : queue) if (w.thread && blocked(w)) w.owner=newOwner;
        if (next) finish(h,*next,0);
        return {0};
    }
};
} // namespace pjdv
