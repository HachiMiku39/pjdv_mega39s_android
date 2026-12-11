#pragma once
#include "GuestWindowImages.h"
#include "GuestDisplayReceipt.h"
#include <array>
#include <deque>
#include <optional>
#include <utility>

// All accesses take the Session mutex. Each producer provides a complete replay of the
// named guest image; only the guest's subsequent matching present request releases it.
class GuestFrameMailbox {
  public:
    struct Key {
        uint64_t run, window, texture;
        uint32_t index;
        bool operator==(const Key &b) const {
            return run == b.run && window == b.window && texture == b.texture && index == b.index;
        }
    };
    struct Frame {
        Key key;
        GuestWindowImages::Encode encode;
        GuestWindowImages::Ticket ticket{};
        bool clearOnly{};
        GuestDisplayReceipt displayDone{};
    };
    uint64_t begin() {
        clear();
        active = ++generation;
        return active;
    }
    void end(uint64_t run) {
        if (run != active)
            return;
        clear();
        active = 0;
    }
    bool prepare(Key key, GuestWindowImages::Encode encode, bool clearOnly = false) {
        if (!valid(key) || !encode || staged[key.index])
            return false;
        staged[key.index] = Frame{key, std::move(encode), {}, clearOnly};
        return true;
    }
    void discard(Key key) {
        if (valid(key))
            staged[key.index].reset();
    }
    bool present(Key key, GuestDisplayReceipt done = {}) {
        if (!valid(key))
            return false;
        auto &pending = staged[key.index];
        if (!pending || !(pending->key == key))
            return false;
        if (ready.size() >= 2) {
            pending.reset();
            return false;
        }
        pending->displayDone=std::move(done);
        ready.push_back(std::move(*pending));
        pending.reset();
        return true;
    }
    uint64_t run() const { return active; }
    std::deque<Frame> ready;

  private:
    uint64_t active{}, generation{};
    std::array<std::optional<Frame>, 2> staged{};
    void clear() {
        staged = {};
        ready.clear();
    }
    bool valid(Key k) const { return active && k.run == active && k.window && k.texture && k.index < 2; }
};

// Called by the Vulkan command translator after resolving a complete guest window write.
bool pjdvPrepareGuestOutput(uint64_t session, GuestFrameMailbox::Key key, GuestWindowImages::Encode encode);
