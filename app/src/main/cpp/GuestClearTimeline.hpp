#pragma once
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <functional>
#include <memory>
#include <optional>
#include <string_view>
#include <unordered_map>
#include <vector>

namespace pjdv {
// Summarizes only full writes to one of the two acquired window textures. Opaque writes
// discard previous color facts. A later complete ClearTexture can establish a new one.
class GuestClearTimeline {
  public:
    using Args = std::array<uint64_t, 8>;
    using Color = std::array<float, 4>;
    using Read = std::function<bool(uint64_t, void *, size_t)>;
    using Accept = std::function<bool(uint64_t, uint64_t)>;
    enum class Op {
        Begin,
        End,
        Call,
        Copy,
        Release,
        Clear,
        DirectWrite,
        BindTargets,
        DepthWrite,
        UploadTexture,
        CounterWrite,
        Unknown
    };
    static std::optional<Op> named(std::string_view n) {
        if (n == "nvnTextureWriteTexels" || n == "nvnTextureWriteTexelsStrided" ||
            n == "nvnMemoryPoolFlushMappedRange" || n == "nvnBufferFlushMappedRange" ||
            n == "nvnTextureFlushTexels" || n == "nvnTextureInitialize" || n == "nvnTextureFinalize" ||
            n == "nvnMemoryPoolFinalize")
            return Op::DirectWrite;
        if (n == "nvnDeviceFinalizeCommandHandle")
            return Op::Release;
        constexpr std::string_view prefix = "nvnCommandBuffer";
        if (n.substr(0, prefix.size()) != prefix)
            return {};
        auto method = n.substr(prefix.size());
        if (method == "BeginRecording")
            return Op::Begin;
        if (method == "EndRecording")
            return Op::End;
        if (method == "CallCommands")
            return Op::Call;
        if (method == "CopyCommands")
            return Op::Copy;
        if (method == "Barrier" || method == "WaitEvent" || method == "WaitSync" || method == "FenceSync")
            return {};
        if (method == "SetRenderTargets")
            return Op::BindTargets;
        if (method == "ClearDepthStencil")
            return Op::DepthWrite;
        if (method == "CopyBufferToTexture")
            return Op::UploadTexture;
        if (method == "ReportCounter")
            return Op::CounterWrite;
        if (method == "ClearTexture")
            return Op::Clear;
        // State-only methods cannot modify a window texture until a later draw/dispatch.
        for (std::string_view p : {"Set", "Bind", "Get", "Is", "Add", "PushDebug", "PopDebug", "InsertDebug"})
            if (method.substr(0, p.size()) == p)
                return {};
        if (method == "Initialize" || method == "Finalize")
            return {};
        return Op::Unknown;
    }
    std::function<bool(uint64_t, uint64_t, bool)> disjoint;
    void lostCoverage() {
        trusted = false;
        pending.clear();
    }
    void forget(uint64_t object) {
        pending.erase(object);
        if (inFlight)
            interfered = true;
    }
    void record(Op op, const Args &a, uint64_t ret, const Read &read, const Accept &isWindowView) {
        if (!trusted)
            return;
        if (op == Op::DirectWrite) {
            if (inFlight)
                interfered = true;
            pending.clear();
            return;
        }
        if (op == Op::Release) {
            handles.erase(a[1]);
            return;
        }
        if (op == Op::Begin) {
            if (open.size() >= 128 && !open.count(a[0])) {
                lostCoverage();
                return;
            }
            open[a[0]] = {};
            return;
        }
        if (op == Op::End) {
            auto i = open.find(a[0]);
            handles.erase(ret);
            if (i == open.end() || !ret)
                return;
            if (handles.size() >= 256) {
                lostCoverage();
                return;
            }
            handles.emplace(ret, Handle{++generation, std::make_shared<const List>(std::move(i->second))});
            open.erase(i);
            return;
        }
        auto it = open.find(a[0]);
        if (it == open.end())
            return; // Closed command lists cannot receive writes.
        auto &list = it->second;
        if (op == Op::Unknown) {
            poison(list);
            return;
        }
        if (op == Op::BindTargets) {
            append(list, {Kind::BindDepth, a[4], 0, {}, {}});
            return;
        }
        if (op == Op::DepthWrite) {
            append(list, {Kind::DepthWrite, 0, 0, {}, {}});
            return;
        }
        if (op == Op::UploadTexture) {
            append(list, {Kind::TextureWrite, a[2], 0, {}, {}});
            return;
        }
        if (op == Op::CounterWrite) {
            if (a[1] != 0 && a[1] != 1 && a[1] != 0x10) {
                poison(list);
                return;
            }
            append(list, {Kind::BufferWrite, a[2], 0, {}, {}});
            return;
        }
        if (op == Op::Clear) {
            // Copy arguments while recording. These are ordinary client pointers, and may
            // be overwritten by the game before nvnQueueSubmitCommands eventually executes.
            std::array<int32_t, 6> region{};
            Color rgba{};
            if (!a[1] || !isWindowView(a[1], a[2]) || uint32_t(a[5]) != 15 || !a[3] || !a[4] ||
                !read(a[3], region.data(), sizeof(region)) ||
                region != std::array<int32_t, 6>{0, 0, 0, 1280, 720, 1} ||
                !read(a[4], rgba.data(), sizeof(rgba)) || !std::all_of(rgba.begin(), rgba.end(), [](float v) {
                    return std::isfinite(v) && v >= 0.f && v <= 1.f;
                })) {
                append(list, {Kind::TextureWrite, a[1], 0, {}, {}});
                return;
            }
            append(list, {Kind::Clear, a[1], 0, rgba, {}});
            return;
        }
        const uint32_t count = uint32_t(a[1]);
        if (!a[2] || !count || count > 128 || a[2] > UINT64_MAX - 8 * count) {
            poison(list);
            return;
        }
        for (unsigned j = 0; j < count; ++j) {
            uint64_t ref{};
            if (!read(a[2] + j * 8, &ref, 8)) {
                poison(list);
                return;
            }
            auto h = handles.find(ref);
            if (h == handles.end()) {
                poison(list);
                continue;
            }
            Step step{op == Op::Copy ? Kind::Copy : Kind::Call, ref, h->second.generation, {}, {}};
            if (op == Op::Copy) {
                if (h->second.list->copyDepth >= 16) {
                    poison(list);
                    continue;
                }
                step.copied = h->second.list;
                list.copyDepth = std::max(list.copyDepth, h->second.list->copyDepth + 1);
            }
            append(list, std::move(step));
        }
    }
    struct Submission {
        uint64_t queue{};
        bool readable = true;
        std::vector<std::pair<uint64_t, uint64_t>> handles;
    };
    Submission beginSubmit(const Args &a, const Read &read) {
        if (inFlight)
            lostCoverage();
        inFlight = true;
        interfered = false;
        Submission s;
        s.queue = a[0];
        uint32_t n = uint32_t(a[1]);
        if (!trusted || n > 128 || (n && (!a[2] || a[2] > UINT64_MAX - 8 * n))) {
            s.readable = false;
            return s;
        }
        for (uint32_t i = 0; i < n; ++i) {
            uint64_t h{};
            if (!read(a[2] + 8 * i, &h, 8)) {
                s.readable = false;
                break;
            }
            auto pos = handles.find(h);
            s.handles.emplace_back(h, pos == handles.end() ? 0 : pos->second.generation);
        }
        return s;
    }
    void finishSubmit(const Submission &s) {
        inFlight = false;
        if (interfered) {
            pending.clear();
            boundDepth.reset();
            return;
        }
        if (!trusted)
            return;
        if (!queue)
            queue = s.queue;
        else if (queue != s.queue) {
            lostCoverage();
            return;
        }
        if (!s.readable) {
            pending.clear();
            boundDepth.reset();
            return;
        }
        uint32_t budget = 4096;
        for (auto [ref, gen] : s.handles) {
            auto h = handles.find(ref);
            if (!gen || h == handles.end() || h->second.generation != gen) {
                pending.clear();
                boundDepth.reset();
                continue;
            }
            if (!replay(*h->second.list, budget, 0)) {
                pending.clear();
                boundDepth.reset();
                return;
            }
        }
    }
    std::optional<Color> take(uint64_t q, uint64_t tex) {
        auto i = pending.find(tex);
        if (inFlight || !trusted || queue != q || i == pending.end())
            return {};
        Color color = i->second;
        pending.erase(i);
        return color;
    }

  private:
    enum class Kind { Unknown, Clear, Call, Copy, BindDepth, DepthWrite, TextureWrite, BufferWrite };
    struct List;
    struct Step {
        Kind kind;
        uint64_t object{}, generation{};
        Color color{};
        std::shared_ptr<const List> copied;
    };
    struct List {
        unsigned copyDepth{};
        bool opaque{};
        std::vector<Step> steps;
    };
    struct Handle {
        uint64_t generation;
        std::shared_ptr<const List> list;
    };
    bool trusted = true, inFlight = false, interfered = false;
    uint64_t generation{}, queue{};
    std::unordered_map<uint64_t, List> open;
    std::unordered_map<uint64_t, Handle> handles;
    std::unordered_map<uint64_t, Color> pending;
    static void poison(List &l) {
        l.opaque = true;
        l.copyDepth = 0;
        l.steps.clear();
    }
    static void append(List &l, Step step) {
        if (l.steps.size() >= 128)
            poison(l);
        l.steps.push_back(std::move(step));
    }
    std::optional<uint64_t> boundDepth;
    void applyWrite(uint64_t address, bool isBuffer) {
        for (auto i = pending.begin(); i != pending.end();) {
            if (!disjoint || !disjoint(i->first, address, isBuffer))
                i = pending.erase(i);
            else
                ++i;
        }
    }
    bool replay(const List &list, uint32_t &budget, unsigned depth) {
        if (depth >= 16 || !budget)
            return false;
        --budget;
        if (list.opaque) {
            pending.clear();
            boundDepth.reset();
        }
        for (auto &step : list.steps) {
            if (!budget)
                return false;
            --budget;
            if (step.kind == Kind::Clear) {
                applyWrite(step.object,false); // A second window texture can alias the first.
                if (pending.size() >= 4 && !pending.count(step.object))
                    pending.clear();
                pending[step.object] = step.color;
            } else if (step.kind == Kind::BindDepth) {
                boundDepth = step.object;
            } else if (step.kind == Kind::DepthWrite) {
                if (!boundDepth)
                    pending.clear();
                else if (*boundDepth)
                    applyWrite(*boundDepth, false);
            } else if (step.kind == Kind::TextureWrite || step.kind == Kind::BufferWrite) {
                applyWrite(step.object, step.kind == Kind::BufferWrite);
            } else if (step.kind == Kind::Copy) {
                if (!step.copied || !replay(*step.copied, budget, depth + 1))
                    return false;
            } else if (step.kind == Kind::Call) {
                auto h = handles.find(step.object);
                if (h == handles.end() || h->second.generation != step.generation) {
                    pending.clear();
                    boundDepth.reset();
                    continue;
                }
                if (!replay(*h->second.list, budget, depth + 1))
                    return false;
            } else
                pending.clear();
        }
        return true;
    }
};
} // namespace pjdv
