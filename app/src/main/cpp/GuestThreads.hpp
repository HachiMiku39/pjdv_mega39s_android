#pragma once

#include "GuestEvents.hpp"
#include <unicorn/unicorn.h>
#include <unicorn/arm64.h>
#include <algorithm>
#include <array>
#include <chrono>
#include <cstdint>
#include <functional>
#include <memory>

namespace pjdv {

// Only the CPU worker switches these contexts. Guest memory and kernel objects
// belong to the process; each thread owns its register image and TLS address.
class GuestThreads {
    using Clock = std::chrono::steady_clock;
    struct FreeContext { void operator()(uc_context* p) const { if (p) uc_context_free(p); } };
    using Context = std::unique_ptr<uc_context,FreeContext>;
public:
    enum class State { Created, Runnable, Sleeping, Waiting, Parked, Exited };
    struct WaitObject {
        GuestEvents::Event event;
        uint32_t threadHandle=0;
    };
    struct Thread {
        uint32_t handle=0;
        uint64_t id=0,tls=0,coreMask=0,entry=0,arg=0,sp=0,fpcr=0,fpsr=0;
        int priority=0,core=0;
        State state=State::Created;
        bool handleOpen=true, initialized=false, resultPending=false, indexPending=false;
        uint32_t result=0,index=0;
        Clock::time_point deadline=Clock::time_point::max();
        std::array<WaitObject,64> waits{};
        uint32_t waitCount=0;
        Context context;
    };
    enum class Poll { Ready, Invalid, Foreign, Pending };
    std::function<void(uint32_t)> onParkTimeout;

    bool initialize(uc_engine* cpu, uint64_t mainPc, uint64_t sp, uint64_t tls, int priority, int core) {
        pristine=allocate(cpu);
        if (!pristine || uc_context_save(cpu,pristine.get())!=UC_ERR_OK) return false;
        auto& main=threads[0];
        main.context=allocate(cpu);
        if (!main.context) return false;
        count=1;
        main.handle=0x100; main.id=1; main.priority=priority; main.core=core;
        main.tls=tls; main.sp=sp; main.entry=mainPc; main.coreMask=1ull<<core;
        main.state=State::Runnable;
        return true;
    }
    uint32_t nextHandle() const { return count<threads.size()?0x100+uint32_t(count):0; }
    uint32_t create(uc_engine* cpu,uint64_t entry,uint64_t arg,uint64_t sp,uint64_t tls,int priority,int core) {
        uint32_t h=nextHandle();
        if (!h || core<0 || core>3) return 0;
        auto ctx=allocate(cpu);
        if (!ctx) return 0;
        auto& t=threads[count++];
        t.context=std::move(ctx); t.handle=h; t.id=count; t.entry=entry; t.arg=arg;
        t.sp=sp; t.tls=tls; t.priority=priority; t.core=core; t.coreMask=1ull<<core;
        uc_reg_read(cpu,UC_ARM64_REG_FPCR,&t.fpcr);
        uc_reg_read(cpu,UC_ARM64_REG_FPSR,&t.fpsr);
        return h;
    }
    Thread& current() { return threads[active]; }
    Thread* lookup(uint32_t h) {
        if (h==0xffff8000u) return &current();
        auto* t=byHandle(h);
        return t && t->handleOpen?t:nullptr;
    }
    bool start(uint32_t h) {
        auto* t=lookup(h);
        if (!t || t->state!=State::Created) return false;
        t->state=State::Runnable; return true;
    }
    bool close(uint32_t h) {
        auto* t=byHandle(h);
        if (!t || !t->handleOpen) return false;
        t->handleOpen=false; return true;
    }
    void exitCurrent() { current().state=State::Exited; }
    void sleepCurrent(int64_t ns) {
        if (ns>0) setDeadline(current(),State::Sleeping,ns);
    }
    void parkCurrent(int64_t ns) { setDeadline(current(),State::Parked,ns); }
    bool wake(uint32_t h,uint32_t result) {
        auto* t=byHandle(h);
        if (!t || t->state!=State::Parked) return false;
        complete(*t,result);
        return true;
    }
    Poll poll(const uint32_t* values,uint32_t n,const GuestEvents& events,uint32_t& index) {
        bool found=false;
        for (uint32_t i=0;i<n;++i) {
            bool ready=false;
            if (GuestEvents::isEventHandle(values[i])) {
                uint32_t unused=0;
                auto p=events.poll(values+i,1,unused);
                if (p==GuestEvents::Wait::InvalidHandle) return Poll::Invalid;
                ready=p==GuestEvents::Wait::Ready;
            } else if (auto* t=lookup(values[i])) {
                ready=t->state==State::Exited;
            } else {
                return byHandle(values[i])?Poll::Invalid:Poll::Foreign;
            }
            if (ready && !found) { found=true; index=i; }
        }
        return found?Poll::Ready:Poll::Pending;
    }
    void waitCurrent(const uint32_t* hs,uint32_t n,int64_t ns,const GuestEvents& events) {
        auto& t=current();
        // Horizon retains object references while waiting, even if another thread closes a handle.
        for (uint32_t i=0;i<n;++i) {
            if (GuestEvents::isEventHandle(hs[i])) t.waits[i]={events.reference(hs[i]),0};
            else t.waits[i]={{},lookup(hs[i])->handle};
        }
        t.waitCount=n; setDeadline(t,State::Waiting,ns);
    }
    Clock::time_point nextWake() const {
        auto time=Clock::time_point::max();
        for (size_t i=0;i<count;++i) {
            const auto& t=threads[i];
            if (t.state==State::Sleeping || t.state==State::Waiting || t.state==State::Parked)
                time=std::min(time,t.deadline);
        }
        return time;
    }
    void update() {
        const auto now=Clock::now();
        for (size_t i=0;i<count;++i) {
            auto& t=threads[i];
            if (t.state==State::Waiting) {
                for (uint32_t j=0;j<t.waitCount;++j) {
                    const auto& w=t.waits[j];
                    const bool signaled=w.event ? w.event->load() : byHandle(w.threadHandle)->state==State::Exited;
                    if (signaled) {
                        complete(t,0); t.indexPending=true; t.index=j;
                        break;
                    }
                }
                if (t.state==State::Waiting && now>=t.deadline) complete(t,GuestEvents::timedOut);
            } else if (t.state==State::Sleeping && now>=t.deadline) {
                t.state=State::Runnable;
            } else if (t.state==State::Parked && now>=t.deadline) {
                if (onParkTimeout) onParkTimeout(t.handle);
                if (t.state==State::Parked) complete(t,GuestEvents::timedOut);
            }
        }
    }
    size_t runnable() const {
        size_t n=0;
        for (size_t i=0;i<count;++i) n+=threads[i].state==State::Runnable;
        return n;
    }
    size_t size() const { return count; }
    int choose() const {
        // Give each virtual core a turn; priorities are ordered within a core.
        for (int step=1;step<=4;++step) {
            int core=(threads[active].core+step)&3;
            int best=-1;
            for (size_t k=1;k<=count;++k) {
                size_t i=(active+k)%count;
                const auto& t=threads[i];
                if (t.state==State::Runnable && t.core==core && (best<0 || t.priority<threads[best].priority))
                    best=int(i);
            }
            if (best>=0) return best;
        }
        return -1;
    }
    bool resume(uc_engine* cpu,size_t next) {
        active=next;
        auto& t=current();
        if (!t.initialized) {
            if (uc_context_restore(cpu,pristine.get())!=UC_ERR_OK) return false;
            uint64_t x1=next?0:t.handle;
            if (uc_reg_write(cpu,UC_ARM64_REG_PC,&t.entry)!=UC_ERR_OK ||
                uc_reg_write(cpu,UC_ARM64_REG_SP,&t.sp)!=UC_ERR_OK ||
                uc_reg_write(cpu,UC_ARM64_REG_X0,&t.arg)!=UC_ERR_OK ||
                uc_reg_write(cpu,UC_ARM64_REG_X1,&x1)!=UC_ERR_OK ||
                uc_reg_write(cpu,UC_ARM64_REG_TPIDRRO_EL0,&t.tls)!=UC_ERR_OK ||
                uc_reg_write(cpu,UC_ARM64_REG_FPCR,&t.fpcr)!=UC_ERR_OK ||
                uc_reg_write(cpu,UC_ARM64_REG_FPSR,&t.fpsr)!=UC_ERR_OK) return false;
            t.initialized=true;
        } else if (uc_context_restore(cpu,t.context.get())!=UC_ERR_OK) return false;
        if (t.resultPending) {
            uint64_t value=t.result;
            if (uc_reg_write(cpu,UC_ARM64_REG_X0,&value)!=UC_ERR_OK) return false;
            t.resultPending=false;
        }
        if (t.indexPending) {
            uint64_t value=t.index;
            if (uc_reg_write(cpu,UC_ARM64_REG_X1,&value)!=UC_ERR_OK) return false;
            t.indexPending=false;
        }
        return true;
    }
    bool save(uc_engine* cpu) { return uc_context_save(cpu,current().context.get())==UC_ERR_OK; }
    void clear() { for (auto& t : threads) t.context.reset(); pristine.reset(); }
private:
    static Context allocate(uc_engine* cpu) {
        uc_context* result=nullptr;
        if (uc_context_alloc(cpu,&result)!=UC_ERR_OK) return {};
        return Context(result);
    }
    Thread* byHandle(uint32_t h) {
        if (h<0x100 || h-0x100>=count) return nullptr;
        return &threads[h-0x100];
    }
    static void setDeadline(Thread& t,State state,int64_t ns) {
        t.state=state;
        const auto now=Clock::now();
        t.deadline=ns<0 || std::chrono::nanoseconds(ns)>=Clock::time_point::max()-now ?
            Clock::time_point::max():now+std::chrono::nanoseconds(ns);
    }
    static void complete(Thread& t,uint32_t result) {
        for (uint32_t i=0;i<t.waitCount;++i) t.waits[i]={};
        t.waitCount=0;
        t.result=result; t.resultPending=true; t.state=State::Runnable;
    }
    std::array<Thread,64> threads{};
    size_t active=0,count=0;
    Context pristine;
};
} // namespace pjdv
