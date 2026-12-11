#pragma once
#include "GuestSpriteTextures.hpp"
#include <algorithm>
#include <array>
#include <cstdint>
#include <cstring>
#include <functional>
#include <memory>
#include <optional>
#include <string_view>
#include <unordered_map>
#include <variant>
#include <vector>

namespace pjdv {

// Watches the public NVN API. No physical GPU address is treated as a CPU
// pointer. Only indexed draws associated with one of the three verified title
// programs are sampled.
class GuestSpriteGeometry {
  public:
    enum class Op {
        PoolReset,
        PoolStorage,
        PoolFlags,
        PoolInit,
        PoolAddress,
        PoolEnd,
        BufferReset,
        BufferStorage,
        BufferInit,
        BufferAddress,
        BufferEnd,
        Program,
        ProgramExt,
        ProgramEnd,
        Begin,
        End,
        BindProgram,
        BindBuffer,
        BindBuffers,
        VertexUniform,
        VertexUniforms,
        FragmentTexture,
        FragmentTextures,
        TexturePool,
        SamplerPool,
        Target,
        StreamStride,
        BindStreams,
        DrawElements,
        DrawBase,
        CallCommands,
        CopyCommands,
        FinalizeHandle
    };
    using Call = std::variant<Op, GuestSpriteTextures::Op>;
    using Args = std::array<uint64_t, 8>;
    using Read = std::function<bool(uint64_t, void *, size_t)>;
    using Hash = std::function<uint64_t(const void *, size_t)>;
    struct TextureSample {
        GuestSpriteTextures::Bound binding;
        // A packaged NVN texture's CPU backing. Surface rendering or GPU writes may supersede it.
        std::vector<uint8_t> storage;
    };
    struct Sample {
        uint32_t kind{}, stride{}, primitive{};
        int32_t base{};
        std::vector<uint16_t> indices;
        std::vector<uint8_t> vertices;
        // CPU snapshot taken before guest queue execution. Shader updates in recorded commands
        // and GPU-written resources must also be resolved before this draw may be presented.
        std::vector<uint8_t> vertexConstants;
        uint64_t colorTarget{}, texturePool{}, samplerPool{};
        std::array<uint64_t, 3> fragmentHandles{};
        std::array<std::optional<TextureSample>, 3> textures;
    };
    std::array<std::optional<Sample>, 3> firstSubmitted;
    bool disjointWrite(uint64_t window, uint64_t target, bool buffer) const {
        auto w = descriptors.description(window);
        if (!w || !w->pool || !pools.count(w->pool))
            return false;
        const auto &p = pools.at(w->pool);
        if (p.flags & 0x300u)
            return false; // physical/virtual alias pools need page-level mapping.
        auto slice =
            [&](const GuestSpriteTextures::Desc &desc) -> std::optional<std::pair<uint64_t, uint64_t>> {
            if (desc.pool != w->pool || desc.offset >= p.bytes)
                return {};
            uint64_t length = desc.storageSize ? desc.storageSize : p.bytes - desc.offset;
            if (length > p.bytes - desc.offset)
                return {};
            return std::pair<uint64_t, uint64_t>{p.cpu + desc.offset, length};
        };
        auto wr = slice(*w);
        if (!wr || !target)
            return false;
        std::optional<std::pair<uint64_t, uint64_t>> change;
        if (!buffer) {
            if (auto d = descriptors.description(target))
                change = slice(*d);
        } else {
            // NVNcounterData is two uint64_t. Require a GPU mapping owned by this same
            // texture heap. Separate address spaces/memory pools may alias and are rejected.
            auto a = cpuAddress(target, 16);
            bool same =
                p.gpu && target >= p.gpu && target - p.gpu < p.bytes && 16 <= p.bytes - (target - p.gpu);
            for (const auto &member : buffers) {
                const auto &b = member.second;
                if (b.pool == w->pool && b.gpu && target >= b.gpu && target - b.gpu < b.bytes &&
                    16 <= b.bytes - (target - b.gpu))
                    same = true;
            }
            if (same && a)
                change = std::pair<uint64_t, uint64_t>{*a, 16};
        }
        return change &&
               (change->first + change->second <= wr->first || wr->first + wr->second <= change->first);
    }
    bool isRgbaWindow(uint64_t texture, uint64_t view) const { return descriptors.isRgbaWindow(texture, view); }
    std::optional<std::pair<uint64_t,uint64_t>> windowBacking(uint64_t texture) const {
        if (!isRgbaWindow(texture,0)) return {};
        const auto d=descriptors.description(texture);
        const auto p=pools.find(d->pool);
        if (p==pools.end() || (p->second.flags & 0x300u) || d->offset>=p->second.bytes) return {};
        const uint64_t available=p->second.bytes-d->offset;
        const uint64_t bytes=d->storageSize ? d->storageSize : available;
        if (bytes>available || bytes<1280u*720u*4u) return {};
        return std::pair{p->second.cpu+d->offset,bytes};
    }
    std::function<bool(uint64_t)> wantsOutput;
    std::function<bool(std::shared_ptr<const Sample>)> stageIsolated;
    uint64_t recognizedPrograms{}, indexedDraws{}, unresolvedBuffers{};
    static std::optional<Call> named(std::string_view name) {
        using Pair = std::pair<std::string_view, Op>;
        static constexpr Pair names[] = {{"nvnMemoryPoolBuilderSetDefaults", Op::PoolReset},
                                         {"nvnMemoryPoolBuilderSetStorage", Op::PoolStorage},
                                         {"nvnMemoryPoolBuilderSetFlags", Op::PoolFlags},
                                         {"nvnMemoryPoolInitialize", Op::PoolInit},
                                         {"nvnMemoryPoolGetBufferAddress", Op::PoolAddress},
                                         {"nvnMemoryPoolFinalize", Op::PoolEnd},
                                         {"nvnBufferBuilderSetDefaults", Op::BufferReset},
                                         {"nvnBufferBuilderSetStorage", Op::BufferStorage},
                                         {"nvnBufferInitialize", Op::BufferInit},
                                         {"nvnBufferGetAddress", Op::BufferAddress},
                                         {"nvnBufferFinalize", Op::BufferEnd},
                                         {"nvnProgramSetShaders", Op::Program},
                                         {"nvnProgramSetShadersExt", Op::ProgramExt},
                                         {"nvnProgramFinalize", Op::ProgramEnd},
                                         {"nvnCommandBufferBeginRecording", Op::Begin},
                                         {"nvnCommandBufferEndRecording", Op::End},
                                         {"nvnCommandBufferBindProgram", Op::BindProgram},
                                         {"nvnCommandBufferBindVertexBuffer", Op::BindBuffer},
                                         {"nvnCommandBufferBindVertexBuffers", Op::BindBuffers},
                                         {"nvnCommandBufferBindUniformBuffer", Op::VertexUniform},
                                         {"nvnCommandBufferBindUniformBuffers", Op::VertexUniforms},
                                         {"nvnCommandBufferBindTexture", Op::FragmentTexture},
                                         {"nvnCommandBufferBindTextures", Op::FragmentTextures},
                                         {"nvnCommandBufferSetTexturePool", Op::TexturePool},
                                         {"nvnCommandBufferSetSamplerPool", Op::SamplerPool},
                                         {"nvnCommandBufferSetRenderTargets", Op::Target},
                                         {"nvnVertexStreamStateSetStride", Op::StreamStride},
                                         {"nvnCommandBufferBindVertexStreamState", Op::BindStreams},
                                         {"nvnCommandBufferDrawElements", Op::DrawElements},
                                         {"nvnCommandBufferDrawElementsBaseVertex", Op::DrawBase},
                                         {"nvnCommandBufferCallCommands", Op::CallCommands},
                                         {"nvnCommandBufferCopyCommands", Op::CopyCommands},
                                         {"nvnDeviceFinalizeCommandHandle", Op::FinalizeHandle}};
        for (auto [key, op] : names)
            if (key == name)
                return op;
        if (auto t = GuestSpriteTextures::named(name))
            return *t;
        return {};
    }
    void returned(const Call &op, const Args &a, uint64_t ret, const Read &read, const Hash &hash) {
        if (auto t = std::get_if<GuestSpriteTextures::Op>(&op))
            descriptors.returned(*t, a, ret, read);
        else
            returned(std::get<Op>(op), a, ret, read, hash);
    }
    void returned(Op op, const Args &a, uint64_t ret, const Read &read, const Hash &hash) {
        const auto obj = a[0];
        switch (op) {
        case Op::PoolFlags:
            if (builderFlags.count(obj) || builderFlags.size() < 1024)
                builderFlags[obj] = uint32_t(a[1]);
            if (poolBuilders.count(obj))
                poolBuilders[obj].flags = uint32_t(a[1]);
            break;
        case Op::PoolReset:
            builderFlags.erase(obj);
            poolBuilders.erase(obj);
            break;
        case Op::PoolStorage:
            poolBuilders.erase(obj);
            if (obj && bounded(a[1], a[2]) && poolBuilders.size() < 1024)
                poolBuilders[obj] = {a[1], a[2], 0, 0,
                                     builderFlags.count(obj) ? builderFlags.at(obj) : UINT32_MAX};
            break;
        case Op::PoolInit:
            forgetPool(obj);
            if ((ret & 255) && pools.size() < 1024 && poolBuilders.count(a[1]))
                pools[obj] = poolBuilders.at(a[1]);
            break;
        case Op::PoolAddress:
            if (pools.count(obj) && bounded(ret, pools.at(obj).bytes))
                pools.at(obj).gpu = ret;
            break;
        case Op::PoolEnd:
            forgetPool(obj);
            break;
        case Op::BufferReset:
            bufferBuilders.erase(obj);
            break;
        case Op::BufferStorage: {
            bufferBuilders.erase(obj);
            auto p = pools.find(a[1]);
            if (p != pools.end() && a[2] < p->second.bytes && a[3] && a[3] <= p->second.bytes - a[2] &&
                bufferBuilders.size() < 2048)
                bufferBuilders[obj] = {p->second.cpu + a[2], a[3], 0, a[1]};
            break;
        }
        case Op::BufferInit:
            buffers.erase(obj);
            if ((ret & 255) && buffers.size() < 4096 && bufferBuilders.count(a[1]))
                buffers[obj] = bufferBuilders.at(a[1]);
            break;
        case Op::BufferAddress:
            if (buffers.count(obj) && bounded(ret, buffers.at(obj).bytes))
                buffers.at(obj).gpu = ret;
            break;
        case Op::BufferEnd:
            buffers.erase(obj);
            break;
        case Op::Program:
        case Op::ProgramExt: {
            programs.erase(obj);
            if (!(ret & 255) || uint32_t(a[1]) != 2 || !a[2] || !hash || programs.size() >= 64)
                break;
            const uint32_t step = op == Op::Program ? 16 : 24;
            if (!bounded(a[2], 2 * step))
                break;
            std::array<uint64_t, 2> ids{};
            std::array<uint8_t, 0x880> control{};
            for (unsigned i = 0; i < 2; ++i) {
                uint64_t at{};
                if (!read(a[2] + i * step + 8, &at, 8) || !bounded(at, control.size()) ||
                    !read(at, control.data(), control.size()))
                    break;
                ids[i] = hash(control.data(), control.size());
            }
            for (unsigned k = 0; k < 3; ++k) {
                if ((ids[0] == pairs[k][0] && ids[1] == pairs[k][1]) ||
                    (ids[1] == pairs[k][0] && ids[0] == pairs[k][1])) {
                    programs[obj] = k;
                    ++recognizedPrograms;
                    break;
                }
            }
            break;
        }
        case Op::ProgramEnd:
            programs.erase(obj);
            break;
        case Op::StreamStride: {
            uint64_t snapshot{};
            if ((a[1] == 24 || a[1] == 32) && read(obj, &snapshot, sizeof(snapshot)) &&
                streamStrides.size() < 256) {
                auto [it, inserted] = streamStrides.emplace(snapshot, uint32_t(a[1]));
                if (!inserted && it->second != a[1])
                    it->second = 0;
            }
            break;
        }
        case Op::Begin:
            if (recordings.count(obj) || recordings.size() < 128)
                recordings[obj] = {};
            break;
        case Op::End: {
            auto it = recordings.find(obj);
            if (it != recordings.end()) {
                handles.erase(ret);
                if (ret && handles.size() < 256 && !it->second.draws.empty())
                    handles.emplace(ret, Handle{++generation, std::move(it->second.draws)});
                recordings.erase(it);
            }
            break;
        }
        case Op::FinalizeHandle:
            handles.erase(a[1]);
            break;
        default: {
            auto it = recordings.find(obj);
            if (it == recordings.end())
                break;
            auto &r = it->second;
            if (op == Op::CallCommands || op == Op::CopyCommands) {
                appendNested(r.draws, r.resources, a, read, op == Op::CopyCommands);
                r.program = {};
                r.vertex = {};
                r.resources = {};
                r.resources.established = 0x7f;
                r.stride = 0;
                break;
            }
            if (op == Op::BindProgram) {
                // NVN vertex=0x1, fragment=0x2. Dropping a partial bind prevents stale
                // composition.
                r.program = {};
                if ((uint32_t(a[2]) & 3) == 3 && programs.count(a[1]))
                    r.program = programs.at(a[1]);
            } else if (op == Op::BindStreams) {
                r.stride = 0;
                uint64_t signature{};
                if (uint32_t(a[1]) > 0 && uint32_t(a[1]) <= 16 && read(a[2], &signature, sizeof(signature)) &&
                    streamStrides.count(signature))
                    r.stride = streamStrides.at(signature);
            } else if (op == Op::Target) {
                r.resources.established |= 1;
                r.resources.color = 0;
                // Only a single, unaliased color view is directly usable as a guest window.
                uint64_t view{};
                if (uint32_t(a[1]) == 1 && a[2] &&
                    (!a[3] || (read(a[3], &view, 8) && descriptors.plainWindowView(view))))
                    read(a[2], &r.resources.color, 8);
            } else if (op == Op::TexturePool) {
                r.resources.established |= 2;
                r.resources.texturePool = a[1];
            } else if (op == Op::SamplerPool) {
                r.resources.established |= 4;
                r.resources.samplerPool = a[1];
            } else if (op == Op::VertexUniform && uint32_t(a[1]) == 0 && uint32_t(a[2]) == 0) {
                r.resources.established |= 8;
                r.resources.transform = {a[3], a[4]};
            } else if (op == Op::VertexUniforms && uint32_t(a[1]) == 0 && uint32_t(a[2]) == 0) {
                r.resources.established |= 8;
                r.resources.transform = {};
                if (uint32_t(a[3]) > 0 && uint32_t(a[3]) <= 16)
                    read(a[4], &r.resources.transform, sizeof(r.resources.transform));
            } else if (op == Op::FragmentTexture && uint32_t(a[1]) == 1 && uint32_t(a[2]) < 3) {
                r.resources.established |= (16u << uint32_t(a[2]));
                r.resources.handles[uint32_t(a[2])] = a[3];
            } else if (op == Op::FragmentTextures && uint32_t(a[1]) == 1 && uint32_t(a[2]) < 3) {
                uint32_t first = uint32_t(a[2]), count = uint32_t(a[3]);
                if (count > 0 && count <= 128) {
                    size_t n = std::min<uint32_t>(count, 3 - first);
                    r.resources.established |= ((1u << n) - 1u) << (4 + first);
                    std::fill_n(r.resources.handles.begin() + first, n, 0);
                    read(a[4], r.resources.handles.data() + first, n * 8);
                }
            } else if (op == Op::BindBuffer && uint32_t(a[1]) == 0)
                r.vertex = {a[2], a[3]};
            else if (op == Op::BindBuffers && uint32_t(a[1]) == 0) {
                r.vertex = {};
                if (uint32_t(a[2]) >= 1 && uint32_t(a[2]) <= 16)
                    read(a[3], &r.vertex, sizeof(r.vertex));
            } else if ((op == Op::DrawElements || op == Op::DrawBase) && r.program &&
                       (!firstSubmitted[*r.program] || (*r.program == 0 && stageIsolated && !staged))) {
                uint32_t count = uint32_t(a[3]), prim = uint32_t(a[1]);
                int32_t base = op == Op::DrawBase ? int32_t(a[5]) : 0;
                if (r.stride == (*r.program == 2 ? 32 : 24) && uint32_t(a[2]) == 1 && count && count <= 65536 &&
                    (prim == 4 || prim == 5) && r.draws.size() < 64)
                    r.draws.push_back({*r.program, prim, count, base, r.vertex, a[4], r.resources, {}});
            }
            break;
        }
        }
    }

    // Snapshot at the original queue's submit entry, before its driver executes.
    // The results represent CPU-visible geometry, with bounds checked. Texture
    // contents, uniforms and GPU writes are separate.
    void submitting(const Args &a, const Read &read) {
        const uint32_t n = uint32_t(a[1]);
        if (!n || n > 128 || !bounded(a[2], n * 8u))
            return;
        for (uint32_t i = 0; i < n; ++i) {
            uint64_t h{};
            if (!read(a[2] + 8 * i, &h, 8))
                return;
            auto it = handles.find(h);
            if (it == handles.end())
                continue;
            for (auto &d : it->second.draws) {
                if (!live(d))
                    continue;
                ++indexedDraws;
                const bool candidate =
                    d.kind == 0 && !staged && stageIsolated && wantsOutput && wantsOutput(d.resources.color);
                if (firstSubmitted[d.kind] && !candidate)
                    continue;
                if (firstSubmitted[d.kind]) {
                    auto source = descriptors.bound(d.resources.texturePool, d.resources.samplerPool,
                                                    d.resources.handles[0]);
                    if (!source || !source->desc.packaged || source->desc.format != 0x4b || !source->sampling)
                        continue;
                }
                uint32_t stride = d.kind == 2 ? 32 : 24;
                auto ia = cpuAddress(d.indices, 2 * d.count);
                if (!ia) {
                    ++unresolvedBuffers;
                    continue;
                }
                Sample sample{};
                sample.kind = d.kind;
                sample.stride = stride;
                sample.primitive = d.primitive;
                sample.base = d.base;
                sample.indices.resize(d.count);
                if (!read(*ia, sample.indices.data(), sample.indices.size() * 2)) {
                    ++unresolvedBuffers;
                    continue;
                }
                auto range = std::minmax_element(sample.indices.begin(), sample.indices.end());
                const int64_t first = int64_t(*range.first) + d.base, last = int64_t(*range.second) + d.base;
                if (first < 0 || last < first || (uint64_t(last) + 1) * stride > d.vertex.bytes ||
                    (uint64_t(last) + 1) * stride > 1024 * 1024)
                    continue;
                const size_t used = (size_t(last) + 1) * stride;
                auto va = cpuAddress(d.vertex.address, used);
                if (!va) {
                    ++unresolvedBuffers;
                    continue;
                }
                sample.vertices.resize(used);
                if (!read(*va, sample.vertices.data(), sample.vertices.size())) {
                    ++unresolvedBuffers;
                    continue;
                }
                sample.colorTarget = d.resources.color;
                sample.texturePool = d.resources.texturePool;
                sample.samplerPool = d.resources.samplerPool;
                sample.fragmentHandles = d.resources.handles;
                for (unsigned j = 0; j < 3; ++j) {
                    auto bound =
                        descriptors.bound(sample.texturePool, sample.samplerPool, sample.fragmentHandles[j]);
                    if (!bound)
                        continue;
                    TextureSample source{*bound, {}};
                    auto &desc = source.binding.desc;
                    auto pool = pools.find(desc.pool);
                    if (desc.packaged && desc.format == 0x4b && desc.target == 1 && desc.samples <= 1 &&
                        desc.width && desc.width <= 2048 && desc.height && desc.height <= 1024 &&
                        desc.depth == 1 && desc.levels && desc.levels <= 12 && desc.layout[0] <= 5 &&
                        desc.storageSize && desc.storageSize <= 4u * 1024 * 1024 && pool != pools.end() &&
                        desc.offset < pool->second.bytes &&
                        desc.storageSize <= pool->second.bytes - desc.offset) {
                        source.storage.resize(size_t(desc.storageSize));
                        if (!read(pool->second.cpu + desc.offset, source.storage.data(), source.storage.size()))
                            source.storage.clear();
                    }
                    sample.textures[j] = std::move(source);
                }
                auto transform = d.resources.transform;
                if (transform.bytes == 64) {
                    if (auto memory = cpuAddress(transform.address, 64)) {
                        sample.vertexConstants.resize(64);
                        if (!read(*memory, sample.vertexConstants.data(), 64))
                            sample.vertexConstants.clear();
                    }
                }
                if (candidate && sample.textures[0] && !sample.textures[0]->storage.empty() &&
                    sample.textures[0]->binding.sampling && sample.vertexConstants.size() == 64) {
                    if (!firstSubmitted[d.kind])
                        firstSubmitted[d.kind] = sample;
                    staged = stageIsolated(std::make_shared<const Sample>(std::move(sample)));
                } else if (!firstSubmitted[d.kind])
                    firstSubmitted[d.kind] = std::move(sample);
            }
        }
    }

  private:
    static constexpr std::array<std::array<uint64_t, 2>, 3> pairs{{{0xf3329b2c54a47eef, 0x7a29c24fba838b2a},
                                                                   {0x36f85460a1ac1b59, 0x39edbcb0e6bbc351},
                                                                   {0xf428cfd4ec761959, 0x07fbfc971cc5c3c5}}};
    struct Span {
        uint64_t cpu, bytes, gpu, pool;
        uint32_t flags{UINT32_MAX};
    };
    struct Binding {
        uint64_t address{}, bytes{};
    };
    struct Resources {
        uint64_t color{}, texturePool{}, samplerPool{};
        std::array<uint64_t, 3> handles{};
        Binding transform{};
        uint32_t established{};
    };
    struct Source {
        uint64_t handle, generation;
    };
    struct Draw {
        uint32_t kind, primitive, count;
        int32_t base;
        Binding vertex;
        uint64_t indices;
        Resources resources;
        std::vector<Source> calls;
    };
    struct Handle {
        uint64_t generation;
        std::vector<Draw> draws;
    };
    struct Rec {
        std::optional<unsigned> program;
        Binding vertex;
        uint32_t stride{};
        Resources resources{};
        std::vector<Draw> draws;
    };
    GuestSpriteTextures descriptors;
    std::unordered_map<uint64_t, uint32_t> builderFlags;
    std::unordered_map<uint64_t, Span> poolBuilders, pools, bufferBuilders, buffers;
    std::unordered_map<uint64_t, unsigned> programs;
    std::unordered_map<uint64_t, uint32_t> streamStrides;
    std::unordered_map<uint64_t, Rec> recordings;
    std::unordered_map<uint64_t, Handle> handles;
    uint64_t generation{};
    bool staged{};

    bool live(const Draw &draw) const {
        for (auto source : draw.calls) {
            auto it = handles.find(source.handle);
            if (it == handles.end() || it->second.generation != source.generation)
                return false;
        }
        return true;
    }
    void appendNested(std::vector<Draw> &out, const Resources &parent, const Args &a, const Read &read,
                      bool copied) const {
        const uint32_t count = uint32_t(a[1]);
        if (!count || count > 128 || !bounded(a[2], count * 8))
            return;
        for (unsigned i = 0; i < count && out.size() < 64; ++i) {
            uint64_t value{};
            if (!read(a[2] + i * 8, &value, 8))
                return;
            auto it = handles.find(value);
            if (it == handles.end())
                continue;
            for (const auto &draw : it->second.draws) {
                if (out.size() == 64)
                    return;
                if (draw.calls.size() >= 8 || !live(draw))
                    continue;
                out.push_back(draw);
                auto &local = out.back().resources;
                if (!(local.established & 1))
                    local.color = parent.color;
                if (!(local.established & 2))
                    local.texturePool = parent.texturePool;
                if (!(local.established & 4))
                    local.samplerPool = parent.samplerPool;
                if (!(local.established & 8))
                    local.transform = parent.transform;
                for (unsigned slot = 0; slot < 3; ++slot)
                    if (!(local.established & (16u << slot)))
                        local.handles[slot] = parent.handles[slot];
                local.established |= parent.established;
                // CallCommands references source command memory through submit.
                // CopyCommands retains its bytes at record time, while any embedded
                // calls still need theirs.
                if (!copied)
                    out.back().calls.push_back({value, it->second.generation});
            }
        }
    }
    static bool bounded(uint64_t address, uint64_t size) {
        return address && size && size <= UINT64_MAX - address;
    }
    void forgetPool(uint64_t p) {
        descriptors.forgetMemoryPool(p);
        pools.erase(p);
        for (auto *set : {&buffers, &bufferBuilders}) {
            for (auto it = set->begin(); it != set->end();) {
                if (it->second.pool == p)
                    it = set->erase(it);
                else
                    ++it;
            }
        }
    }
    std::optional<uint64_t> cpuAddress(uint64_t gpu, size_t size) const {
        if (!bounded(gpu, size))
            return {};
        std::optional<uint64_t> answer;
        for (auto *set : {&pools, &buffers})
            for (const auto &item : *set) {
                auto s = item.second;
                if (!s.gpu || gpu < s.gpu || gpu - s.gpu >= s.bytes || size > s.bytes - (gpu - s.gpu))
                    continue;
                uint64_t cpu = s.cpu + (gpu - s.gpu);
                if (answer && *answer != cpu)
                    return {};
                answer = cpu;
            }
        return answer;
    }
};
} // namespace pjdv
