#pragma once
#include <array>
#include <cstdint>
#include <cstring>
#include <functional>
#include <optional>
#include <string_view>
#include <unordered_map>
#include <vector>

namespace pjdv {
// Actual SDK descriptors used by an observed fragment texture binding. An NVN handle is
// opaque and must be paired with the active descriptor pools, including across re-registration.
class GuestSpriteTextures {
  public:
    enum class Op {
        TextureHandle,
        TPoolInit,
        TPoolEnd,
        SPoolInit,
        SPoolEnd,
        RegisterTex,
        RegisterSamp,
        BuilderReset,
        Size1,
        Size2,
        Size3,
        Width,
        Height,
        Depth,
        Format,
        Target,
        Levels,
        Samples,
        Flags,
        Stride,
        Storage,
        Layout,
        StorageSize,
        TexInit,
        TexEnd,
        ViewDefault,
        ViewLevels,
        ViewLayers,
        ViewFormat,
        ViewTarget,
        SamplerReset,
        SamplerFilter,
        SamplerWrap,
        SamplerLod,
        SamplerBias,
        SamplerAniso,
        SamplerCompare,
        SamplerBorder,
        SamplerReduce,
        SamplerInit,
        SamplerEnd,
        ViewSwizzle,
        ViewDepth
    };
    using Args = std::array<uint64_t, 8>;
    using Read = std::function<bool(uint64_t, void *, size_t)>;
    struct Desc {
        uint64_t pool{}, offset{}, storageSize{};
        uint32_t width{1}, height{1}, depth{1}, levels{1}, format{}, target{1}, samples{}, flags{}, stride{};
        std::array<uint8_t, 8> layout{};
        bool packaged{};
    };
    struct View {
        int32_t level{}, levels{-1}, layer{}, layers{-1}, format{-1}, target{-1}, depthMode{-1};
        std::array<int32_t, 4> swizzle{-1, -1, -1, -1};
    };
    struct Sampling {
        uint32_t minFilter{4}, magFilter{1}, wrapS{1}, wrapT{1}, compare{}, reduction{};
        float lodMin{-1000.f}, lodMax{1000.f}, bias{}, anisotropy{1.f};
        bool borderModified{};
    };
    static bool floats(Op op) {
        return op == Op::SamplerLod || op == Op::SamplerBias || op == Op::SamplerAniso;
    }
    struct Bound {
        uint64_t texture{}, sampler{};
        Desc desc{};
        View view{};
        std::optional<Sampling> sampling;
    };
    static std::optional<Op> named(std::string_view s) {
        using P = std::pair<std::string_view, Op>;
        static constexpr P names[] = {{"nvnDeviceGetTextureHandle", Op::TextureHandle},
                                      {"nvnTexturePoolInitialize", Op::TPoolInit},
                                      {"nvnTexturePoolFinalize", Op::TPoolEnd},
                                      {"nvnSamplerPoolInitialize", Op::SPoolInit},
                                      {"nvnSamplerPoolFinalize", Op::SPoolEnd},
                                      {"nvnTexturePoolRegisterTexture", Op::RegisterTex},
                                      {"nvnSamplerPoolRegisterSampler", Op::RegisterSamp},
                                      {"nvnTextureBuilderSetDefaults", Op::BuilderReset},
                                      {"nvnTextureBuilderSetSize1D", Op::Size1},
                                      {"nvnTextureBuilderSetSize2D", Op::Size2},
                                      {"nvnTextureBuilderSetSize3D", Op::Size3},
                                      {"nvnTextureBuilderSetWidth", Op::Width},
                                      {"nvnTextureBuilderSetHeight", Op::Height},
                                      {"nvnTextureBuilderSetDepth", Op::Depth},
                                      {"nvnTextureBuilderSetFormat", Op::Format},
                                      {"nvnTextureBuilderSetTarget", Op::Target},
                                      {"nvnTextureBuilderSetLevels", Op::Levels},
                                      {"nvnTextureBuilderSetSamples", Op::Samples},
                                      {"nvnTextureBuilderSetFlags", Op::Flags},
                                      {"nvnTextureBuilderSetStride", Op::Stride},
                                      {"nvnTextureBuilderSetStorage", Op::Storage},
                                      {"nvnTextureBuilderSetPackagedTextureLayout", Op::Layout},
                                      {"nvnTextureBuilderGetStorageSize", Op::StorageSize},
                                      {"nvnTextureInitialize", Op::TexInit},
                                      {"nvnTextureFinalize", Op::TexEnd},
                                      {"nvnSamplerBuilderSetDefaults", Op::SamplerReset},
                                      {"nvnSamplerBuilderSetMinMagFilter", Op::SamplerFilter},
                                      {"nvnSamplerBuilderSetWrapMode", Op::SamplerWrap},
                                      {"nvnSamplerBuilderSetLodClamp", Op::SamplerLod},
                                      {"nvnSamplerBuilderSetLodBias", Op::SamplerBias},
                                      {"nvnSamplerBuilderSetMaxAnisotropy", Op::SamplerAniso},
                                      {"nvnSamplerBuilderSetCompare", Op::SamplerCompare},
                                      {"nvnSamplerBuilderSetReductionFilter", Op::SamplerReduce},
                                      {"nvnSamplerBuilderSetBorderColor", Op::SamplerBorder},
                                      {"nvnSamplerBuilderSetBorderColori", Op::SamplerBorder},
                                      {"nvnSamplerBuilderSetBorderColorui", Op::SamplerBorder},
                                      {"nvnSamplerInitialize", Op::SamplerInit},
                                      {"nvnSamplerFinalize", Op::SamplerEnd},
                                      {"nvnTextureViewSetDefaults", Op::ViewDefault},
                                      {"nvnTextureViewSetLevels", Op::ViewLevels},
                                      {"nvnTextureViewSetLayers", Op::ViewLayers},
                                      {"nvnTextureViewSetFormat", Op::ViewFormat},
                                      {"nvnTextureViewSetTarget", Op::ViewTarget},
                                      {"nvnTextureViewSetSwizzle", Op::ViewSwizzle},
                                      {"nvnTextureViewSetDepthStencilMode", Op::ViewDepth}};
        for (auto [name, op] : names)
            if (s == name)
                return op;
        return {};
    }
    static float floatArg(uint64_t value) {
        uint32_t bits = uint32_t(value);
        float f;
        std::memcpy(&f, &bits, 4);
        return f;
    }
    void returned(Op op, const Args &a, uint64_t result, const Read &read) {
        const uint64_t id = a[0];
        if (!id)
            return;
        switch (op) {
        case Op::TextureHandle: {
            if (!result || (handles.size() >= 4096 && !handles.count(result)))
                break;
            Ids pair{uint32_t(a[1]), uint32_t(a[2])};
            auto [it, added] = handles.emplace(result, pair);
            if (!added && (!it->second || *it->second != pair))
                it->second.reset();
            break;
        }
        case Op::TPoolInit:
        case Op::SPoolInit: {
            auto &p = op == Op::TPoolInit ? texPools : sampPools;
            p.erase(id);
            uint32_t n = uint32_t(a[3]);
            if ((result & 255) && n && n <= 65536 && p.size() < 16)
                p.emplace(id, Pool{n, {}});
            break;
        }
        case Op::TPoolEnd:
            texPools.erase(id);
            break;
        case Op::SPoolEnd:
            sampPools.erase(id);
            break;
        case Op::RegisterTex:
        case Op::RegisterSamp: {
            auto &p = op == Op::RegisterTex ? texPools : sampPools;
            auto i = p.find(id);
            uint32_t index = uint32_t(a[1]);
            if (i == p.end() || index >= i->second.count)
                break;
            auto &slots = i->second.slots;
            slots.erase(index);
            if (!a[2] || slots.size() >= 4096)
                break;
            Slot v{a[2], 0, {}, {}};
            if (op == Op::RegisterTex) {
                auto t = textures.find(a[2]);
                if (t == textures.end())
                    break;
                v.generation = t->second.generation;
                if (a[3]) {
                    auto w = views.find(a[3]);
                    if (w == views.end())
                        break;
                    v.view = w->second;
                }
            }
            if (op == Op::RegisterSamp && samplers.count(a[2]))
                v.sampling = samplers.at(a[2]);
            slots.emplace(index, v);
            break;
        }
        case Op::SamplerReset:
            if (samplerBuilders.size() < 1024 || samplerBuilders.count(id))
                samplerBuilders[id] = {};
            break;
        case Op::SamplerEnd:
            samplers.erase(id);
            break;
        case Op::SamplerInit: {
            samplers.erase(id);
            if ((result & 255) && samplers.size() < 2048 && samplerBuilders.count(a[1]))
                samplers[id] = samplerBuilders.at(a[1]);
            break;
        }
        case Op::SamplerFilter:
        case Op::SamplerWrap:
        case Op::SamplerLod:
        case Op::SamplerBias:
        case Op::SamplerAniso:
        case Op::SamplerCompare:
        case Op::SamplerBorder:
        case Op::SamplerReduce: {
            auto i = samplerBuilders.find(id);
            if (i == samplerBuilders.end())
                break;
            auto &v = i->second;
            if (op == Op::SamplerFilter) {
                v.minFilter = uint32_t(a[1]);
                v.magFilter = uint32_t(a[2]);
            } else if (op == Op::SamplerWrap) {
                v.wrapS = uint32_t(a[1]);
                v.wrapT = uint32_t(a[2]);
            } else if (op == Op::SamplerLod) {
                v.lodMin = floatArg(a[6]);
                v.lodMax = floatArg(a[7]);
            } else if (op == Op::SamplerBias)
                v.bias = floatArg(a[6]);
            else if (op == Op::SamplerAniso)
                v.anisotropy = floatArg(a[6]);
            else if (op == Op::SamplerCompare)
                v.compare = uint32_t(a[1]);
            else if (op == Op::SamplerReduce)
                v.reduction = uint32_t(a[1]);
            else
                v.borderModified = true;
            break;
        }
        case Op::BuilderReset:
            if (builders.count(id) || builders.size() < 512)
                builders[id] = Desc{};
            break;
        case Op::TexInit: {
            textures.erase(id);
            auto b = builders.find(a[1]);
            if ((result & 255) && b != builders.end() && textures.size() < 8192)
                textures.emplace(id, Texture{++generation, b->second});
            break;
        }
        case Op::TexEnd:
            textures.erase(id);
            break;
        case Op::ViewDefault:
            if (views.count(id) || views.size() < 2048)
                views[id] = {};
            break;
        case Op::ViewLevels:
        case Op::ViewLayers:
        case Op::ViewFormat:
        case Op::ViewTarget:
        case Op::ViewDepth:
        case Op::ViewSwizzle: {
            auto i = views.find(id);
            if (i == views.end())
                break;
            auto &v = i->second;
            switch (op) {
            case Op::ViewLevels:
                v.level = int32_t(a[1]);
                v.levels = int32_t(a[2]);
                break;
            case Op::ViewLayers:
                v.layer = int32_t(a[1]);
                v.layers = int32_t(a[2]);
                break;
            case Op::ViewFormat:
                v.format = int32_t(a[1]);
                break;
            case Op::ViewTarget:
                v.target = int32_t(a[1]);
                break;
            case Op::ViewDepth:
                v.depthMode = int32_t(a[1]);
                break;
            default:
                for (unsigned j = 0; j < 4; ++j)
                    v.swizzle[j] = int32_t(a[j + 1]);
            }
            break;
        }
        default: {
            auto i = builders.find(id);
            if (i == builders.end())
                break;
            auto &d = i->second;
            uint32_t value = uint32_t(a[1]);
            // Any layout mutation invalidates the earlier storage-size query.
            if (op != Op::Storage && op != Op::StorageSize)
                d.storageSize = 0;
            switch (op) {
            case Op::Width:
                d.width = value;
                break;
            case Op::Height:
                d.height = value;
                break;
            case Op::Depth:
                d.depth = value;
                break;
            case Op::Size1:
                d.width = value;
                d.height = d.depth = 1;
                break;
            case Op::Size2:
                d.width = value;
                d.height = uint32_t(a[2]);
                d.depth = 1;
                break;
            case Op::Size3:
                d.width = value;
                d.height = uint32_t(a[2]);
                d.depth = uint32_t(a[3]);
                break;
            case Op::Format:
                d.format = value;
                break;
            case Op::Target:
                d.target = value;
                break;
            case Op::Levels:
                d.levels = value;
                break;
            case Op::Samples:
                d.samples = value;
                break;
            case Op::Flags:
                d.flags = value;
                break;
            case Op::Stride:
                d.stride = value;
                break;
            case Op::Storage:
                d.pool = a[1];
                d.offset = a[2];
                break;
            case Op::Layout:
                d.packaged = a[1] && read(a[1], d.layout.data(), d.layout.size());
                break;
            case Op::StorageSize:
                d.storageSize = result;
                break;
            default:
                break;
            }
        }
        }
    }
    const Desc *description(uint64_t texture) const {
        auto pos = textures.find(texture);
        return pos == textures.end() ? nullptr : &pos->second.desc;
    }
    bool isRgbaWindow(uint64_t texture, uint64_t view) const {
        auto i = textures.find(texture);
        if (i == textures.end())
            return false;
        const auto &d = i->second.desc;
        return d.width == 1280 && d.height == 720 && d.depth == 1 && d.target == 1 && d.format == 0x25 &&
               d.levels == 1 && d.samples <= 1 && plainWindowView(view);
    }
    bool plainWindowView(uint64_t address) const {
        if (!address)
            return true;
        auto i = views.find(address);
        if (i == views.end())
            return false;
        const auto &v = i->second;
        if (v.level || v.layer || (v.levels != -1 && v.levels != 1) || (v.layers != -1 && v.layers != 1) ||
            (v.format != -1 && v.format != 0x25) || (v.target != -1 && v.target != 1))
            return false;
        for (unsigned j = 0; j < 4; ++j)
            if (v.swizzle[j] != -1 && v.swizzle[j] != int(j + 2))
                return false;
        return true;
    }
    void forgetMemoryPool(uint64_t pool) {
        for (auto it = textures.begin(); it != textures.end();) {
            if (it->second.desc.pool == pool)
                it = textures.erase(it);
            else
                ++it;
        }
        for (auto &builder : builders)
            if (builder.second.pool == pool)
                builder.second.pool = 0;
    }
    std::optional<Bound> bound(uint64_t texturePool, uint64_t samplerPool, uint64_t handle) const {
        auto t = texPools.find(texturePool), s = sampPools.find(samplerPool);
        auto h = handles.find(handle);
        if (t == texPools.end() || s == sampPools.end() || h == handles.end() || !h->second)
            return {};
        auto img = t->second.slots.find((*h->second)[0]), smp = s->second.slots.find((*h->second)[1]);
        if (img == t->second.slots.end() || smp == s->second.slots.end())
            return {};
        auto tex = textures.find(img->second.object);
        if (tex == textures.end() || img->second.generation != tex->second.generation)
            return {};
        return Bound{img->second.object, smp->second.object, tex->second.desc, img->second.view,
                     smp->second.sampling};
    }

  private:
    using Ids = std::array<uint32_t, 2>;
    struct Texture {
        uint64_t generation;
        Desc desc;
    };
    struct Slot {
        uint64_t object, generation;
        View view;
        std::optional<Sampling> sampling;
    };
    struct Pool {
        uint32_t count;
        std::unordered_map<uint32_t, Slot> slots;
    };
    uint64_t generation{};
    std::unordered_map<uint64_t, Desc> builders;
    std::unordered_map<uint64_t, Sampling> samplerBuilders, samplers;
    std::unordered_map<uint64_t, Texture> textures;
    std::unordered_map<uint64_t, View> views;
    std::unordered_map<uint64_t, Pool> texPools, sampPools;
    std::unordered_map<uint64_t, std::optional<Ids>> handles;
};
} // namespace pjdv
