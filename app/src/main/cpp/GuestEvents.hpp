#pragma once

#include <array>
#include <atomic>
#include <cstdint>
#include <memory>

namespace pjdv {

// Handles belong to one guest process. Copies share a manual-reset signal,
// and closing a copy leaves the service and its other readers alive.
class GuestEvents {
public:
    using Event = std::shared_ptr<std::atomic_bool>;
    static constexpr uint32_t invalidHandle = 0xe401, invalidState = 0xfa01, timedOut = 0xea01;
    static constexpr uint32_t invalidPointer = (115u << 9) | 1u, outOfRange = (119u << 9) | 1u;
    static constexpr uint32_t firstHandle = 0x30000000, limitHandle = 0x40000000;
    static Event create(bool value = false) { return std::make_shared<std::atomic_bool>(value); }
    static void signal(const Event& event) { event->store(true); }
    static void clear(const Event& event) { event->store(false); }
    static bool isEventHandle(uint32_t handle) { return handle >= firstHandle && handle < limitHandle; }

    uint32_t copyReadable(const Event& event) {
        if (!event || nextHandle == limitHandle) return 0;
        for (auto& slot : handles) {
            if (!slot.event) { slot = {nextHandle++, event}; return slot.handle; }
        }
        return 0;
    }
    Event reference(uint32_t handle) const {
        const auto* slot = lookup(handle);
        return slot ? slot->event : Event{};
    }
    bool close(uint32_t handle) {
        for (auto& slot : handles) {
            if (slot.event && slot.handle == handle) { slot = {}; return true; }
        }
        return false;
    }
    uint32_t reset(uint32_t handle, bool requireSignal) {
        auto* slot = lookup(handle);
        if (!slot) return invalidHandle;
        bool wasSignaled = slot->event->exchange(false);
        return requireSignal && !wasSignaled ? invalidState : 0;
    }

    enum class Wait { Ready, InvalidHandle, ForeignHandle, Unsignaled };
    Wait poll(const uint32_t* values, uint32_t count, uint32_t& index) const {
        bool found = false;
        for (uint32_t i = 0; i < count; ++i) {
            if (!isEventHandle(values[i])) return Wait::ForeignHandle;
            auto* slot = lookup(values[i]);
            if (!slot) return Wait::InvalidHandle;
            if (!found && slot->event->load()) { index = i; found = true; }
        }
        return found ? Wait::Ready : Wait::Unsignaled;
    }
private:
    struct Slot { uint32_t handle = 0; Event event; };
    const Slot* lookup(uint32_t handle) const {
        for (const auto& slot : handles)
            if (slot.event && slot.handle == handle) return &slot;
        return nullptr;
    }
    std::array<Slot,256> handles{};
    uint32_t nextHandle = firstHandle;
};

}  // namespace pjdv
