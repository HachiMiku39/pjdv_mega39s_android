#pragma once
#include <array>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <memory>

namespace pjdv {
// HID owns one read-only guest memory object per application. Every copied
// handle maps the same pages, and mappings remain valid when a handle closes.
class GuestHidMemory {
public:
    static constexpr size_t size=0x40000;
    static constexpr uint32_t first=0x28000000, end=0x29000000;
    static bool owns(uint32_t handle) { return handle>=first && handle<end; }
    bool touchActive=false, npadActive=false;
    uint32_t supportedStyles=0;
    uint16_t supportedSlots=0x1ff;
    uint8_t* data() const { return storage.get(); }
    uint32_t copy() {
        if (next==end) return 0;
        if (!storage) {
            void* aligned=nullptr;
            if (posix_memalign(&aligned,4096,size)!=0) return 0;
            std::memset(aligned,0,size);
            storage.reset(static_cast<uint8_t*>(aligned));
        }
        for (auto& h:handles) if (!h) { h=next++; return h; }
        return 0;
    }
    bool valid(uint32_t handle) const {
        if (owns(handle)) for (auto h:handles) if (h==handle) return true;
        return false;
    }
    bool close(uint32_t handle) {
        if (owns(handle)) for (auto& h:handles) if (h==handle) { h=0; return true; }
        return false;
    }
private:
    std::array<uint32_t,64> handles{};
    uint32_t next=first;
    std::unique_ptr<uint8_t,decltype(&std::free)> storage{nullptr,std::free};
};
}
