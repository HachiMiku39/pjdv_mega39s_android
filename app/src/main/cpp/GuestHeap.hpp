#pragma once

#include <algorithm>
#include <cstdint>
#include <memory>
#include <unicorn/unicorn.h>

namespace pjdv {
// Process accounting for the 4 GiB Switch configuration used by M39. The
// virtual charge includes untouched NSO BSS. Host residency is tracked separately.
struct GuestHeap {
    static constexpr uint64_t pool=3285ull<<20, alignment=2ull<<20;
    static constexpr uint32_t invalidSize=0xca01, outOfMemory=0xd001, invalidState=0xd401, limitReached=0x10801;
    uint64_t size=0;
    static uint64_t chargeImages(uint64_t bytes) {
        return bytes>=pool ? pool : (bytes+alignment-1)&~(alignment-1);
    }
    uint32_t validate(uint64_t requested,uint64_t capacity,uint64_t otherCharges,bool mappedTail) const {
        if (requested%alignment || requested>(4ull<<30)) return invalidSize;
        if (requested>capacity) return outOfMemory;
        if (requested<size && mappedTail) return invalidState;
        if (requested>size && (otherCharges>pool || requested>pool-otherCharges)) return limitReached;
        return 0;
    }

    // Only pages the guest touched have Unicorn regions. Whole-region growth
    // consumes no backing; discarding committed pages makes later growth zero-filled.
    static bool discard(uc_engine* cpu,uint64_t begin,uint64_t end,uint64_t& resident) {
        uc_mem_region* regions=nullptr;
        uint32_t count=0;
        if (uc_mem_regions(cpu,&regions,&count)!=UC_ERR_OK) return false;
        std::unique_ptr<uc_mem_region,decltype(&uc_free)> owner(regions,uc_free);
        for (uint32_t i=0;i<count;++i) {
            const uint64_t lo=std::max(begin,regions[i].begin),hi=std::min(end,regions[i].end+1);
            if (hi<=lo) continue;
            if (hi-lo>resident || uc_mem_unmap(cpu,lo,hi-lo)!=UC_ERR_OK) return false;
            resident-=hi-lo;
        }
        return true;
    }
};
} // namespace pjdv
