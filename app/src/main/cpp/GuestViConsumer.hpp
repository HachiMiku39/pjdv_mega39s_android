#pragma once
#include "GuestDisplayReceipt.h"
#include "GuestNvnDispatch.hpp"
#include "GuestViLayer.hpp"

namespace pjdv {
class GuestViConsumer {
public:
    using Present = GuestNvnDispatch::Present;
    using Backing = std::pair<uint64_t,uint64_t>;
    using Submit = std::function<bool(const Present&, const GuestDisplayReceipt&)>;
    uint64_t submitted{}, completed{};
    void observe(const Present& event, const std::optional<Backing>& backing, uint64_t sequenceAfter) {
        if (event.index>=2) return;
        auto& old=candidates[event.index];
        old.reset();
        // Match the single BufferQueue publication that took place inside this original
        // nvnQueuePresentTexture call. An asynchronous or ambiguous publication needs more evidence.
        if (!backing || !sequenceAfter || sequenceAfter-event.sequenceBefore!=1 ||
            event.sequenceBefore>=sequenceAfter) return;
        old=Candidate{event,*backing,sequenceAfter,{}};
    }
    void pump(GuestViLayer& layer, const GuestViLayer::FenceReady& signaled, const Submit& submit) {
        for (auto& f:inFlight) {
            if (f && f->done->load(std::memory_order_acquire)) {
                if (layer.release(f->slot,f->sequence,{})) ++completed;
                f.reset();
            }
        }
        if (!candidates[0] && !candidates[1]) return;
        const auto* frame=layer.readyFrame(signaled);
        if (!frame) return;
        for (size_t slot=0;slot<candidates.size();++slot) {
            auto& c=candidates[slot];
            if (!c || inFlight[slot] || c->sequence!=frame->sequence || !matches(*frame,*c)) continue;
            if (!c->done) c->done=std::make_shared<std::atomic<bool>>(false);
            GuestViLayer::Frame owned;
            // Only the guest worker changes VI ownership. Reserve the original queued slot
            // before the renderer can see it, restoring the queue on backpressure.
            if (!layer.acquire(signaled,owned)) return;
            if (owned.sequence!=c->sequence || !submit(c->event,c->done)) {
                layer.retry(owned.slot,owned.sequence);
                return;
            }
            inFlight[slot]=InFlight{owned.slot,owned.sequence,std::move(c->done)};
            ++submitted;
            c.reset();
            return;
        }
    }
private:
    struct Candidate {Present event;Backing backing;uint64_t sequence;GuestDisplayReceipt done;};
    struct InFlight {uint32_t slot;uint64_t sequence;GuestDisplayReceipt done;};
    std::array<std::optional<Candidate>,2> candidates;
    std::array<std::optional<InFlight>,2> inFlight;
    static bool matches(const GuestViLayer::Frame& f, const Candidate& c) {
        const auto& b=f.buffer;
        auto word=[&](size_t at){uint32_t v;std::memcpy(&v,b.flattened.data()+at,4);return v;};
        uint64_t colorFormat;std::memcpy(&colorFormat,b.flattened.data()+100,8);
        if (!f.allocation || b.width!=1280 || b.height!=720 || b.format!=1 ||
            word(68)!=1 || word(92)!=1280 || word(96)!=720 || colorFormat!=0x0100532120ULL ||
            word(112)!=uint64_t(b.stride)*4 || word(132)!=0 ||
            b.stride<1280 || b.planeBytes<uint64_t(b.stride)*720*4 ||
            b.offset>f.allocation->size || b.planeBytes>f.allocation->size-b.offset ||
            b.offset>UINT64_MAX-f.allocation->address || f.allocation->address+b.offset!=c.backing.first ||
            c.backing.second<uint64_t(b.stride)*720*4) return false;
        // BqBufferInput: packed timestamp, auto flag, crop, size mode, transforms.
        int32_t crop[4];uint32_t transform[2];
        std::memcpy(crop,f.queueInput.data()+12,sizeof(crop));
        std::memcpy(transform,f.queueInput.data()+32,sizeof(transform));
        return crop[0]==0 && crop[1]==0 && ((crop[2]==0 && crop[3]==0) ||
            (crop[2]==1280 && crop[3]==720)) && !transform[0] && !transform[1];
    }
};
}
