#pragma once
#include "GuestClearTimeline.hpp"
#include "GuestSpriteGeometry.hpp"
#include <algorithm>
#include <array>
#include <cstdint>
#include <functional>
#include <optional>
#include <string>
#include <unordered_map>
#include <vector>

namespace pjdv {

// Observe the game's real AArch64 ABI on entry and after its own driver returns.
// Guest addresses stay guest addresses. Unrecognized procedures continue through the SDK.
class GuestNvnDispatch {
  public:
    enum class Op {
        Sprite,
        Timeline,
        Bootstrap,
        Proc,
        DeviceInit,
        QueueInit,
        QueueFinalize,
        BuilderReset,
        BuilderTextures,
        WindowInit,
        WindowFinalize,
        Acquire,
        Submit,
        Present
    };
    using Args = GuestSpriteGeometry::Args;
    GuestSpriteGeometry sprites;
    GuestNvnDispatch() {
        clear.disjoint = [this](uint64_t window, uint64_t target, bool buf) {
            return sprites.disjointWrite(window, target, buf);
        };
    }
    GuestNvnDispatch(const GuestNvnDispatch &) = delete;
    GuestNvnDispatch &operator=(const GuestNvnDispatch &) = delete;
    using Read = std::function<bool(uint64_t, void *, size_t)>;
    using Watch = std::function<bool(uint64_t)>;
    struct Present {
        uint64_t queue, window, texture;
        uint32_t index;
        std::optional<GuestClearTimeline::Color> clear{};
        uint64_t sequenceBefore{};
    };
    std::function<uint64_t()> viSequence;
    struct Counts {
        uint64_t resolved{}, devices{}, queues{}, windows{}, acquires{}, submits{}, presentCalls{},
            matchedWindowPresents{};
    } counts;
    std::optional<uint32_t> acquiredIndex(uint64_t texture) const {
        for (const auto &window : windows) {
            auto i = acquired.find(window.first);
            if (i == acquired.end())
                continue;
            for (unsigned slot = 0; slot < 2; ++slot)
                if ((i->second & (1u << slot)) && window.second[slot] == texture)
                    return slot;
        }
        return {};
    }
    bool samplerFloatArgs(uint64_t pc) const {
        auto i = spriteEntries.find(pc);
        if (i == spriteEntries.end())
            return false;
        const auto *op = std::get_if<GuestSpriteTextures::Op>(&i->second);
        return op && GuestSpriteTextures::floats(*op);
    }
    using Output = std::function<void(const Present &)>;
    void bootstrap(uint64_t pc, const Watch &watch) { registerCall(pc, Op::Bootstrap, watch); }

    void call(uint64_t thread, uint64_t pc, uint64_t sp, uint64_t lr, const Args &args, const Read &read,
              const Watch &watch, const Output &output, const GuestSpriteGeometry::Hash &hash = {}) {
        // Match both stack and return address. Several calls can share a return site.
        for (size_t n = pending.size(); n > 0; --n) {
            if (pending[n - 1].lr != pc || pending[n - 1].sp != sp || pending[n - 1].thread != thread)
                continue;
            const Frame completed = pending[n - 1];
            pending.erase(pending.begin() + n - 1);
            finish(completed, args[0], read, watch, output, hash);
            break;
        }
        const auto i = entry.find(pc);
        if (i == entry.end() || !i->second.has_value())
            return;
        Frame frame{*i->second, lr, sp, thread, args};
        if (frame.op == Op::Present && viSequence)
            frame.sequenceBefore=viSequence();
        if (frame.op == Op::Sprite) {
            auto pos = spriteEntries.find(pc);
            if (pos == spriteEntries.end())
                return;
            frame.spriteCall = pos->second;
        } else if (frame.op == Op::Submit && queues.count(args[0])) {
            sprites.submitting(args, read);
        }
        if (auto ci = clearEntries.find(pc); ci != clearEntries.end())
            frame.clearCall = ci->second;
        if (frame.op == Op::Submit) {
            if (queues.count(args[0]))
                frame.submission = clear.beginSubmit(args, read);
            else
                clear.lostCoverage();
        }
        switch (frame.op) {
        case Op::Bootstrap:
        case Op::Proc: {
            auto name = procName(args[frame.op == Op::Bootstrap ? 0 : 1], read);
            frame.resolves = name ? named(*name) : std::nullopt;
            if (name && !frame.resolves) {
                frame.spriteCall = GuestSpriteGeometry::named(*name);
                if (frame.spriteCall)
                    frame.resolves = Op::Sprite;
            }
            if (name) {
                frame.resolveClear = GuestClearTimeline::named(*name);
                if (frame.resolveClear && !frame.resolves)
                    frame.resolves = Op::Timeline;
            }
            if (!frame.resolves)
                return;
            break;
        }
        case Op::BuilderTextures: {
            // NVN ABI has int count in W1 followed by a guest pointer array in X2.
            uint32_t count = uint32_t(args[1]);
            if (count == 2 && args[2] && read(args[2], frame.textures.data(), sizeof(frame.textures)) &&
                frame.textures[0] && frame.textures[1] && frame.textures[0] != frame.textures[1])
                frame.hasPair = true;
            break;
        }
        default:
            break;
        }
        if (!lr || (lr & 3) || pending.size() >= 64 || !watch(lr)) {
            if (frame.clearCall || frame.resolveClear || frame.op == Op::Submit)
                clear.lostCoverage();
            return;
        }
        // A forwarding alias may tail-call another driver entry without changing SP/LR.
        // Identical nested lookups can share that single return slot.
        if (!pending.empty() && pending.back().lr == lr && pending.back().sp == sp &&
            pending.back().thread == thread) {
            const auto &prior = pending.back();
            if ((prior.clearCall || frame.clearCall || prior.resolveClear || frame.resolveClear ||
                 prior.submission || frame.submission) &&
                (prior.clearCall != frame.clearCall || prior.resolveClear != frame.resolveClear ||
                 prior.resolves != frame.resolves || prior.submission.has_value() != frame.submission.has_value() ||
                 ((frame.clearCall || frame.submission) && prior.args != frame.args)))
                clear.lostCoverage();
            pending.pop_back();
        }
        pending.push_back(frame);
    }

  private:
    struct Frame {
        Op op;
        uint64_t lr, sp, thread;
        Args args;
        std::optional<Op> resolves{};
        std::optional<GuestSpriteGeometry::Call> spriteCall{};
        std::array<uint64_t, 2> textures{};
        bool hasPair = false;
        std::optional<GuestClearTimeline::Op> clearCall{}, resolveClear{};
        std::optional<GuestClearTimeline::Submission> submission{};
        uint64_t sequenceBefore{};
    };
    std::unordered_map<uint64_t, std::optional<Op>> entry;
    std::vector<Frame> pending;
    GuestClearTimeline clear;
    std::unordered_map<uint64_t, GuestClearTimeline::Op> clearEntries;
    std::unordered_map<uint64_t, GuestSpriteGeometry::Call> spriteEntries;
    std::unordered_map<uint64_t, std::array<uint64_t, 2>> builders, windows;
    std::unordered_map<uint64_t, bool> queues;
    std::unordered_map<uint64_t, uint32_t> acquired;
    static std::optional<Op> named(const std::string &n) {
        static const std::pair<const char *, Op> procs[] = {
            {"nvnDeviceGetProcAddress", Op::Proc},
            {"nvnDeviceInitialize", Op::DeviceInit},
            {"nvnQueueInitialize", Op::QueueInit},
            {"nvnQueueFinalize", Op::QueueFinalize},
            {"nvnWindowBuilderSetDefaults", Op::BuilderReset},
            {"nvnWindowBuilderSetTextures", Op::BuilderTextures},
            {"nvnWindowInitialize", Op::WindowInit},
            {"nvnWindowFinalize", Op::WindowFinalize},
            {"nvnWindowAcquireTexture", Op::Acquire},
            {"nvnQueueSubmitCommands", Op::Submit},
            {"nvnQueuePresentTexture", Op::Present}};
        for (auto [name, op] : procs)
            if (n == name)
                return op;
        return {};
    }
    static std::optional<std::string> procName(uint64_t at, const Read &read) {
        if (!at || at > UINT64_MAX - 80)
            return {};
        std::string value;
        for (size_t i = 0; i < 80; ++i) {
            char c;
            if (!read(at + i, &c, 1))
                return {};
            if (c == 0)
                return value;
            if (c < '!' || c > '~')
                return {};
            value.push_back(c);
        }
        return {};
    }
    void registerCall(uint64_t pc, Op op, const Watch &watch) {
        if (!pc || (pc & 3))
            return;
        auto known = entry.find(pc);
        if (known != entry.end()) {
            if (known->second != op) {
                if (clearEntries.count(pc))
                    clear.lostCoverage();
                known->second.reset();
            } // Ambiguous aliases remain entirely original.
            return;
        }
        if (entry.size() < 256 && watch(pc)) {
            entry.emplace(pc, op);
            if (op != Op::Bootstrap)
                ++counts.resolved;
        }
    }
    void finish(const Frame &f, uint64_t ret, const Read &read, const Watch &watch, const Output &output,
                const GuestSpriteGeometry::Hash &hash) {
        auto a = f.args;
        if (f.clearCall)
            clear.record(*f.clearCall, a, ret, read, [&](uint64_t tex, uint64_t view) {
                return sprites.isRgbaWindow(tex, view) &&
                       std::any_of(windows.begin(), windows.end(),
                                   [&](const auto &w) { return w.second[0] == tex || w.second[1] == tex; });
            });
        switch (f.op) {
        case Op::Timeline:
            break;
        case Op::Sprite:
            if (f.spriteCall)
                sprites.returned(*f.spriteCall, a, ret, read, hash);
            break;
        case Op::Bootstrap:
        case Op::Proc:
            if (f.resolves) {
                registerCall(ret, *f.resolves, watch);
                if (ret && f.resolveClear) {
                    auto [it, ok] = clearEntries.emplace(ret, *f.resolveClear);
                    if ((!ok && it->second != *f.resolveClear) || !entry.count(ret) ||
                        entry.at(ret) != f.resolves)
                        clear.lostCoverage();
                }
                if (*f.resolves == Op::Sprite && f.spriteCall && entry.count(ret) &&
                    entry.at(ret) == Op::Sprite) {
                    auto [it, inserted] = spriteEntries.emplace(ret, *f.spriteCall);
                    if (!inserted && it->second != *f.spriteCall) {
                        if (clearEntries.count(ret))
                            clear.lostCoverage();
                        entry[ret].reset();
                    }
                }
            }
            break;
        case Op::DeviceInit:
            if (a[0] && (ret & 0xff))
                ++counts.devices;
            break;
        case Op::QueueInit:
            queues.erase(a[0]);
            if (a[0] && (ret & 0xff) && queues.size() < 32) {
                queues.emplace(a[0], true);
                ++counts.queues;
            }
            break;
        case Op::QueueFinalize:
            queues.erase(a[0]);
            break;
        case Op::BuilderReset:
            builders.erase(a[0]);
            break;
        case Op::BuilderTextures:
            builders.erase(a[0]);
            if (a[0] && f.hasPair && builders.size() < 32)
                builders.emplace(a[0], f.textures);
            break;
        case Op::WindowInit: {
            windows.erase(a[0]);
            acquired.erase(a[0]);
            auto b = builders.find(a[1]);
            if (a[0] && (ret & 0xff) && b != builders.end() && windows.size() < 8) {
                windows.emplace(a[0], b->second);
                ++counts.windows;
            }
            break;
        }
        case Op::WindowFinalize:
            windows.erase(a[0]);
            acquired.erase(a[0]);
            break;
        case Op::Acquire: {
            auto w = windows.find(a[0]);
            uint32_t slot{};
            if (uint32_t(ret) == 0 && w != windows.end() && read(a[2], &slot, sizeof(slot)) && slot < 2) {
                clear.forget(w->second[slot]);
                acquired[a[0]] |= uint32_t(1) << slot;
                ++counts.acquires;
            }
            break;
        }
        case Op::Submit:
            if (f.submission)
                clear.finishSubmit(*f.submission);
            if (queues.count(a[0]) && int32_t(a[1]) > 0 && a[2])
                ++counts.submits;
            break;
        case Op::Present: {
            ++counts.presentCalls;
            auto w = windows.find(a[1]);
            auto owned = acquired.find(a[1]);
            uint32_t slot = uint32_t(a[2]);
            if (!queues.count(a[0]) || w == windows.end() || owned == acquired.end() || slot >= 2 ||
                !(owned->second & (uint32_t(1) << slot)))
                break;
            owned->second &= ~(uint32_t(1) << slot);
            ++counts.matchedWindowPresents;
            if (output)
                output({a[0], a[1], w->second[slot], slot,
                        sprites.isRgbaWindow(w->second[slot], 0) ? clear.take(a[0], w->second[slot])
                                                                 : std::nullopt, f.sequenceBefore});
            break;
        }
        }
    }
};
} // namespace pjdv
