#pragma once
#include <array>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <algorithm>
#include <limits>
#include <functional>
#include <memory>
#include "GuestEvents.hpp"
#include "GuestNvIoctl.hpp"

namespace pjdv {
// One native-window producer per game session. Parcel integers use little endian.
class GuestViLayer {
    static uint32_t get(const uint8_t* p) {
        uint32_t v; std::memcpy(&v,p,4); return v;
    }
    static void put(uint8_t* p,uint32_t v) { std::memcpy(p,&v,4); }
public:
    static constexpr uint32_t producerId=1;
    static constexpr size_t bufferBytes=0x16c;
    struct Buffer {
        uint32_t width{},height{},stride{},format{},usage{},mapId{},mapHandle{},offset{};
        uint64_t planeBytes{};
        std::array<uint8_t,bufferBytes> flattened{};
    };
    struct Fence {
        uint32_t count{};
        struct Point { uint32_t id,value; } points[4]{};
    };
    static_assert(sizeof(Fence)==36);
    struct Frame {
        uint32_t slot{};
        uint64_t sequence{};
        Buffer buffer;
        Fence acquireFence;
        std::array<uint8_t,84> queueInput{};
        GuestNvIoctl::BufferRef allocation;
    };
    using RetainBuffer=std::function<GuestNvIoctl::BufferRef(const Buffer&)>;
    RetainBuffer retainBuffer;
    using FenceReady=std::function<bool(uint32_t,uint32_t)>;
    uint64_t latestSequence() const { return nextSequence-1; }
    bool configured() const {
        return std::any_of(slots.begin(),slots.end(),[](const Slot& s){return bool(s.frame.allocation);});
    }
    const Frame* readyFrame(const FenceReady& signaled) const {
        const Slot* first=nullptr;
        for (const auto& slot:slots)
            if (slot.state==State::Queued && (!first || slot.frame.sequence<first->frame.sequence)) first=&slot;
        if (!first) return nullptr;
        const auto& fence=first->frame.acquireFence;
        for (size_t i=0;i<fence.count;i++)
            if (!signaled || !signaled(fence.points[i].id,fence.points[i].value)) return nullptr;
        return &first->frame;
    }
    // The display consumer must finish reading the slot or supply its own release fence.
    // The portable CPU/GPU bridge can call these on the guest worker at slice boundaries.
    bool acquire(const FenceReady& signaled,Frame& out) {
        const auto* first=readyFrame(signaled);
        if (!first) return false;
        out=*first;
        slots[out.slot].state=State::Acquired;
        return true;
    }
    bool release(uint32_t index,uint64_t sequence,const Fence& fence) {
        if (index>=slots.size() || fence.count>4) return false;
        auto& slot=slots[index];
        if (slot.state!=State::Acquired || slot.frame.sequence!=sequence) return false;
        slot.release=fence; slot.state=State::Free;
        updateEvent(); return true;
    }
    // Undo a consumer reservation when its host queue declined the image before submission.
    bool retry(uint32_t index,uint64_t sequence) {
        if (index>=slots.size()) return false;
        auto& s=slots[index];
        if (s.state!=State::Acquired || s.frame.sequence!=sequence) return false;
        s.state=State::Queued;
        return true;
    }
    GuestEvents::Event bufferAvailable=GuestEvents::create(false);
    bool adjustRef(uint32_t id,int32_t delta,uint32_t type) {
        if (id!=producerId || type>1 || (delta!=1 && delta!=-1)) return false;
        auto& refs=references[type];
        if ((delta<0 && !refs) || (delta>0 && refs==UINT32_MAX)) return false;
        if (delta>0) ++refs; else --refs;
        return true;
    }
    static std::array<uint8_t,0x3c> nativeWindow(uint32_t binderId) {
        std::array<uint8_t,0x3c> out{};
        put(out.data(),0x28); put(out.data()+4,0x10);
        put(out.data()+8,4); put(out.data()+12,0x38);
        put(out.data()+16,2); put(out.data()+24,binderId);
        std::memcpy(out.data()+0x28,"dispdrv",8);
        return out;
    }
    // HOS TransactParcel / TransactParcelAuto, not an Android OS Binder transaction.
    // Return 0 for an unsupported or invalid wire message; valid error parcels
    // contain the Android status in their payload. Do not mutate before capacity checks.
    size_t transact(uint32_t id,uint32_t code,uint32_t flags,const uint8_t* input,size_t size,
                    uint8_t* output,size_t capacity) {
        if (id!=producerId || flags || !input || size<16 || size>0x1000 || !output || capacity<16) return 0;
        const uint32_t len=get(input),off=get(input+4),objects=get(input+8),objectOff=get(input+12);
        if (off<16 || (off&3) || off>size || len>size-off || (len&3) || objects || objectOff>size ||
            (objectOff && objectOff<off+len)) return 0;
        constexpr char token[]="android.gui.IGraphicBufferProducer";
        constexpr size_t tokenEnd=8+((sizeof(token)*2+3)&~size_t(3));
        const uint8_t* data=input+off;
        if (len<tokenEnd || get(data)!=0x100 || get(data+4)!=sizeof(token)-1) return 0;
        for (size_t i=0;i<sizeof(token);++i)
            if (data[8+i*2]!=uint8_t(token[i]) || data[9+i*2]) return 0;
        const uint8_t* p=data+tokenEnd; const size_t n=len-tokenEnd;
        auto reply=[&](const void* bytes,size_t count)->size_t {
            if (count>capacity-16) return 0;
            put(output,uint32_t(count)); put(output+4,16); put(output+8,0); put(output+12,uint32_t(16+count));
            if (count) std::memcpy(output+16,bytes,count);
            return 16+count;
        };
        if (code==10) { // Connect with a null IProducerListener.
            if (n!=12 || get(p) || get(p+8)>1) return 0;
            const uint32_t api=get(p+4);
            const bool allowed=api>=1 && api<=4 && !connectedApi;
            const int32_t values[]={1280,720,0,0,allowed?0:-22};
            const auto written=reply(values,sizeof(values));
            if (written && allowed) connectedApi=api;
            return written;
        }
        if (code==9) { // Queries answered by this 1280x720 handheld consumer.
            if (n!=4) return 0;
            int32_t value=0;
            switch(get(p)) {
            case 0: case 6: value=1280; break; // WIDTH / DEFAULT_WIDTH
            case 1: case 7: value=720; break;  // HEIGHT / DEFAULT_HEIGHT
            case 2: value=1; break;            // RGBA_8888
            case 3: value=1; break;            // MIN_UNDEQUEUED_BUFFERS
            case 4: value=1; break;            // QueuesToWindowComposer
            case 8: break;                     // TransformHint
            case 9: value=pending()>1; break;  // ConsumerRunningBehind
            default: return 0;
            }
            const int32_t values[]={value,0}; return reply(values,sizeof(values));
        }
        if (code==11) { // Disconnect: only retire buffers after the consumer is finished with them.
            if (n!=4) return 0;
            bool busy=std::any_of(slots.begin(),slots.end(),[](const Slot& s){
                return s.state==State::Queued || s.state==State::Acquired;
            });
            int32_t status=!connectedApi || connectedApi!=get(p) ? -22 : busy ? -16 : 0;
            const auto written=reply(&status,4);
            if (written && !status) { slots={}; connectedApi=0; slotLimit=slots.size(); updateEvent(); }
            return written;
        }
        if (code==2) { // SetBufferCount.
            if (n!=4 || get(p)>slots.size()) return 0;
            uint32_t limit=get(p)?get(p):slots.size();
            bool busy=false;
            for (size_t i=0;i<slots.size();++i)
                if (slots[i].state==State::Dequeued || (i>=limit && slots[i].frame.allocation)) busy=true;
            const int32_t status=busy ? -22 : 0;
            const auto written=reply(&status,4);
            if (written && !busy) { slotLimit=limit; updateEvent(); }
            return written;
        }
        if (code==14) { // Switch SetPreallocatedBuffer, flattened GraphicBuffer + native handle words.
            if (n<8 || get(p)>=slotLimit || get(p+4)>1) return 0;
            const auto index=get(p); auto& slot=slots[index];
            if (slot.state!=State::Free) return 0;
            if (!get(p+4)) {
                if (n!=8) return 0;
                const auto written=reply(nullptr,0);
                if (written) { slot={}; updateEvent(); }
                return written;
            }
            if (n!=16+bufferBytes || get(p+8)!=bufferBytes || get(p+12)) return 0;
            const auto* b=p+16;
            if (get(b)!=0x47424652 || get(b+32) || get(b+36)!=(bufferBytes-40)/4 || get(b+52)!=0xdaffcaff ||
                get(b+84)!=1 || !retainBuffer) return 0;
            Frame frame{};
            frame.slot=index;
            auto& image=frame.buffer;
            image.width=get(b+4); image.height=get(b+8); image.stride=get(b+12);
            image.format=get(b+16); image.usage=get(b+20); image.mapId=get(b+44);
            image.mapHandle=get(b+116); image.offset=get(b+120);
            std::memcpy(&image.planeBytes,b+148,sizeof(image.planeBytes));
            if (!image.width || !image.height || !image.stride || image.width>16384 || image.height>16384 ||
                !image.planeBytes || (!image.mapId && !image.mapHandle)) return 0;
            std::memcpy(image.flattened.data(),b,bufferBytes);
            frame.allocation=retainBuffer(image);
            if (!frame.allocation) return 0;
            const auto written=reply(nullptr,0);
            if (written) { slot={}; slot.frame=std::move(frame); updateEvent(); }
            return written;
        }
        if (code==3) { // DequeueBuffer, hand one free matching slot to the producer.
            if (n!=20 || get(p)>1 || (!!get(p+4)!=!!get(p+8))) return 0;
            uint32_t index=uint32_t(slots.size());
            for (uint32_t i=0;i<slotLimit;++i) {
                const auto& slot=slots[i]; const auto& img=slot.frame.buffer;
                if (slot.state==State::Free && slot.frame.allocation &&
                    (!get(p+4) || (img.width==get(p+4) && img.height==get(p+8))) &&
                    (!get(p+12) || img.format==get(p+12)) && (img.usage&get(p+16))==get(p+16) &&
                    (index==slots.size() || slot.frame.sequence<slots[index].frame.sequence)) {
                    index=i;
                }
            }
            if (!connectedApi || index==slots.size()) {
                const int32_t err[]={-1,0,connectedApi?-11:-19}; return reply(err,sizeof(err));
            }
            auto& slot=slots[index];
            std::array<uint8_t,56> result{};
            put(result.data(),index); put(result.data()+4,1); put(result.data()+8,sizeof(Fence));
            std::memcpy(result.data()+16,&slot.release,sizeof(Fence));
            const auto written=reply(result.data(),result.size());
            if (written) { slot.state=State::Dequeued; slot.release={}; updateEvent(); }
            return written;
        }
        if (code==1) { // RequestBuffer.
            if (n!=4 || get(p)>=slotLimit) return 0;
            auto& slot=slots[get(p)];
            if (slot.state!=State::Dequeued) { const int32_t err[]={0,-22}; return reply(err,sizeof(err)); }
            std::array<uint8_t,16+bufferBytes> result{};
            put(result.data(),1); put(result.data()+4,bufferBytes);
            std::memcpy(result.data()+12,slot.frame.buffer.flattened.data(),bufferBytes);
            auto written=reply(result.data(),result.size());
            if (written) slot.requested=true;
            return written;
        }
        if (code==8) { // CancelBuffer.
            if (n!=12+sizeof(Fence) || get(p)>=slotLimit || get(p+4)!=sizeof(Fence) || get(p+8)) return 0;
            auto& slot=slots[get(p)];
            if (slot.state!=State::Dequeued || get(p+12)>4) return 0;
            auto written=reply(nullptr,0);
            if (written) {
                std::memcpy(&slot.release,p+12,sizeof(Fence));
                slot.state=State::Free; updateEvent();
            }
            return written;
        }
        if (code==7) { // QueueBuffer. Do not mark this presented or release the slot here.
            if (n!=12+84 || get(p)>=slotLimit || get(p+4)!=84 || get(p+8)) return 0;
            auto& slot=slots[get(p)];
            if (slot.state!=State::Dequeued || !slot.requested || get(p+12+48)>4 || nextSequence==0) return 0;
            const uint32_t result[]={1280,720,0,pending()+1,0};
            auto written=reply(result,sizeof(result));
            if (written) {
                std::memcpy(slot.frame.queueInput.data(),p+12,84);
                std::memcpy(&slot.frame.acquireFence,p+12+48,sizeof(Fence));
                slot.frame.sequence=nextSequence++; slot.state=State::Queued;
            }
            return written;
        }
        return 0;
    }
private:
    enum class State { Free,Dequeued,Queued,Acquired };
    struct Slot {
        Frame frame{};
        Fence release{};
        State state=State::Free;
        bool requested=false;
    };
    uint32_t pending() const {
        return uint32_t(std::count_if(slots.begin(),slots.end(),[](const Slot& s){return s.state==State::Queued;}));
    }
    void updateEvent() {
        bufferAvailable->store(std::any_of(slots.begin(),slots.begin()+slotLimit,[](const Slot& slot){
            return slot.state==State::Free && bool(slot.frame.allocation);
        }));
    }
    std::array<Slot,64> slots{};
    uint32_t slotLimit=64;
    uint64_t nextSequence=1;
    uint32_t connectedApi=0;
    uint32_t references[2]{};
};
}
