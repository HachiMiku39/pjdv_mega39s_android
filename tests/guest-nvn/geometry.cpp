#include "../../app/src/main/cpp/GuestSpriteGeometry.hpp"
#include <cassert>
#include <iostream>

using G = pjdv::GuestSpriteGeometry;
using Op = G::Op;
using Args = G::Args;
struct Fixture {
    std::vector<uint8_t> ram = std::vector<uint8_t>(0x20000);
    G state;
    G::Read read = [this](uint64_t a, void *out, size_t n) {
        if (a >= ram.size() || n > ram.size() - a)
            return false;
        std::memcpy(out, ram.data() + a, n);
        return true;
    };
    // Production hashes both complete shader-control blocks; tags here test only
    // dispatch ABI.
    G::Hash taggedId = [](const void *p, size_t n) {
        assert(n == 0x880);
        uint64_t tag{};
        std::memcpy(&tag, p, sizeof(tag));
        return tag;
    };
    static constexpr uint64_t guestCpu = 0x8000, gpu = 0x83000000;
    uint64_t program = 0x650, cmd = 0x680, queue = 0x740, handle = 0xBADA55;
    uint16_t indices[6] = {2, 1, 0, 2, 3, 1};
    void word(size_t a, uint64_t v) { std::memcpy(ram.data() + a, &v, 8); }
    void ret(Op o, Args a, uint64_t v = 0) { state.returned(o, a, v, read, taggedId); }
    Fixture(unsigned kind = 0, bool viaBuffer = false, uint32_t poolFlags = 0x24) {
        const std::array<uint64_t, 2> shaders[] = {{0xf3329b2c54a47eef, 0x7a29c24fba838b2a},
                                                   {0x36f85460a1ac1b59, 0x39edbcb0e6bbc351},
                                                   {0xf428cfd4ec761959, 0x07fbfc971cc5c3c5}};
        word(0x1000, shaders[kind][1]);
        word(0x2000, shaders[kind][0]);
        auto step = kind == 0 ? 16u : 24u;
        word(0x3508, 0x1000);
        word(0x3508 + step, 0x2000);
        ret(kind == 0 ? Op::Program : Op::ProgramExt, {program, 2, 0x3500}, 1);
        assert(state.recognizedPrograms == 1);
        ret(Op::PoolFlags, {0x430, poolFlags});
        ret(Op::PoolStorage, {0x430, guestCpu, 0x4000});
        ret(Op::PoolInit, {0x438, 0x430}, 1);
        if (viaBuffer) {
            ret(Op::BufferStorage, {0x540, 0x438, 0x100, 0x1000});
            ret(Op::BufferInit, {0x548, 0x540}, 1);
            ret(Op::BufferAddress, {0x548}, gpu + 0x100);
        } else {
            ret(Op::PoolAddress, {0x438}, gpu);
        }
        for (uint32_t i = 0; i < 256; ++i)
            ram[guestCpu + 0x100 + i] = uint8_t(255 - i);
        std::memcpy(ram.data() + guestCpu + 0x500, indices, sizeof(indices));
        uint32_t stride = kind == 2 ? 32 : 24;
        word(0x3800, 0x123450008ULL ^ stride);
        ret(Op::StreamStride, {0x3800, stride});
        word(0x3810,
             0x123450008ULL ^ stride); // copied original NVNvertexStreamState
        word(0x6000, handle);
    }
    void descriptorFixture() {
        using T = pjdv::GuestSpriteTextures::Op;
        auto t = [&](T op, Args a, uint64_t val = 0) { state.returned(G::Call{op}, a, val, read, taggedId); };
        word(0x3808, 2);
        t(T::BuilderReset, {0x110});
        t(T::Format, {0x110, 0x4b});
        t(T::Size2, {0x110, 32, 16});
        t(T::Levels, {0x110, 2});
        t(T::Layout, {0x110, 0x3808});
        t(T::StorageSize, {0x110}, 512);
        t(T::Storage, {0x110, 0x438, 0x2800});
        t(T::TexInit, {0x118, 0x110}, 1);
        t(T::ViewDefault, {0x120});
        t(T::ViewLevels, {0x120, 0, 2});
        t(T::ViewSwizzle, {0x120, 2, 3, 4, 5});
        t(T::TPoolInit, {0xDEA8, 0x438, 0, 512}, 1);
        t(T::SPoolInit, {0xDEB0, 0x438, 0, 1024}, 1);
        t(T::RegisterTex, {0xDEA8, 451, 0x118, 0x120});
        t(T::SamplerReset, {0x150});
        t(T::SamplerFilter, {0x150, 3, 1});
        t(T::SamplerWrap, {0x150, 7, 1, 7});
        t(T::SamplerLod, {0x150, 0, 0, 0, 0, 0, 0, 0x7f7fffff});
        t(T::SamplerInit, {0x128, 0x150}, 1);
        t(T::RegisterSamp, {0xDEB0, 308, 0x128});
        t(T::SamplerEnd, {0x128});
        t(T::TextureHandle, {0x130, 451, 308}, 0xdeda);
        t(T::ViewLevels, {0x120, 1, 1}); // descriptor memory captured before client reuses the view
        for (unsigned i = 0; i < 512; ++i)
            ram[guestCpu + 0x2800 + i] = uint8_t(i + 7);
    }
    void record(unsigned stride, int32_t base, uint64_t address, bool multiple = false) {
        ret(Op::Begin, {cmd});
        ret(Op::BindProgram, {cmd, program, 3});
        ret(Op::BindStreams, {cmd, 1, 0x3810});
        word(0x3b00, 0xDEA0);
        ret(Op::Target, {cmd, 1, 0x3b00, 0});
        ret(Op::TexturePool, {cmd, 0xDEA8});
        ret(Op::SamplerPool, {cmd, 0xDEB0});
        ret(Op::VertexUniform, {cmd, 0, 0, gpu + 0x900, 64});
        for (uint32_t i = 0; i < 64; ++i)
            ram[guestCpu + 0x900 + i] = uint8_t(i + 11);
        ret(Op::FragmentTexture, {cmd, 1, 0, 0xdeda});
        word(0x3b18, 0x200);
        word(0x3b20, 0x300);
        ret(Op::FragmentTextures, {cmd, 1, 1, 2, 0x3b18});
        if (multiple) {
            word(0x3a00, address);
            word(0x3a08, stride * 6);
            ret(Op::BindBuffers, {cmd, 0, 1, 0x3a00});
        } else {
            ret(Op::BindBuffer, {cmd, 0, address, stride * 6});
        }
        ret(base ? Op::DrawBase : Op::DrawElements, {cmd, 4, 1, 6, gpu + 0x500, uint32_t(base)});
        ret(Op::End, {cmd}, handle);
    }
    void submit() { state.submitting({queue, 1, 0x6000}, read); }
};

int main() {
    for (uint32_t poolFlags : {0x24u, 0x124u, 0x224u, UINT32_MAX}) {
        Fixture f(0, false, poolFlags);
        f.descriptorFixture();
        using T = pjdv::GuestSpriteTextures::Op;
        auto t = [&](T op, Args a, uint64_t val = 0) { f.state.returned(G::Call{op}, a, val, f.read, f.taggedId); };
        t(T::BuilderReset, {0x280});
        t(T::Storage, {0x280, 0x438, 0x1000});
        t(T::StorageSize, {0x280}, 512);
        t(T::TexInit, {0x288, 0x280}, 1);
        assert(f.state.disjointWrite(0x118, 0x288, false) == (poolFlags == 0x24));
        assert(f.state.disjointWrite(0x118, Fixture::gpu + 0x500, true) == (poolFlags == 0x24));
        t(T::Storage, {0x280, 0x438, 0x2808});
        t(T::TexInit, {0x288, 0x280}, 1);
        assert(!f.state.disjointWrite(0x118, 0x288, false));
        assert(!f.state.disjointWrite(0x118, Fixture::gpu + 0x27ff, true));
        assert(!f.state.disjointWrite(0x118, Fixture::gpu + 0x6000, true));
    }
    for (unsigned kind = 0; kind < 3; ++kind) {
        Fixture f(kind, kind != 1);
        auto stride = kind == 2 ? 32 : 24;
        f.record(stride, kind == 1 ? 0 : 1, Fixture::gpu + 0x100, kind == 2);
        assert(!f.state.firstSubmitted[kind]);
        f.submit();
        auto &s = f.state.firstSubmitted[kind].value();
        assert(s.stride == unsigned(stride) && s.primitive == 4 && s.kind == kind);
        assert(s.base == (kind == 1 ? 0 : 1));
        assert(s.colorTarget == 0xDEA0 && s.texturePool == 0xDEA8 && s.samplerPool == 0xDEB0);
        assert((s.fragmentHandles == std::array<uint64_t, 3>{0xdeda, 0x200, 0x300}));
        assert(s.vertexConstants.size() == 64 &&
               !std::memcmp(s.vertexConstants.data(), &f.ram[Fixture::guestCpu + 0x900], 64));
        assert(s.indices.size() == 6 && std::memcmp(s.indices.data(), f.indices, 12) == 0);
        assert(s.vertices.size() == size_t((4 + s.base) * stride));
        assert(std::memcmp(s.vertices.data(), &f.ram[Fixture::guestCpu + 0x100], s.vertices.size()) == 0);
    }
    for (int change = 0; change < 3; ++change) {
        Fixture f;
        f.descriptorFixture();
        f.record(24, 0, Fixture::gpu + 0x100);
        using T = pjdv::GuestSpriteTextures::Op;
        if (change == 1)
            f.state.returned(G::Call{T::SPoolEnd}, {0xDEB0}, 0, f.read, f.taggedId);
        if (change == 2)
            f.state.returned(G::Call{T::TexInit}, {0x118, 0x110}, 1, f.read, f.taggedId);
        f.submit();
        const auto &img = f.state.firstSubmitted[0].value().textures[0];
        if (change) {
            assert(!img);
            continue;
        }
        assert(img && img->binding.texture == 0x118 && img->binding.sampler == 0x128);
        assert(img->binding.sampling && img->binding.sampling->minFilter == 3 &&
               img->binding.sampling->lodMin == 0.f && img->binding.sampling->lodMax > 1e30f);
        assert(img->binding.view.level == 0 && img->binding.view.levels == 2);
        assert(img->binding.desc.width == 32 && img->binding.desc.height == 16 &&
               img->binding.desc.format == 0x4b);
        assert(img->storage.size() == 512 &&
               !std::memcmp(img->storage.data(), &f.ram[Fixture::guestCpu + 0x2800], 512));
    }
    {
        Fixture f;
        f.descriptorFixture();
        unsigned callbacks = 0;
        f.state.wantsOutput = [](uint64_t t) { return t == 0xDEA0; };
        f.state.stageIsolated = [&](std::shared_ptr<const G::Sample> s) {
            ++callbacks;
            return s->colorTarget == 0xDEA0 && s->textures[0]->storage.size() == 512;
        };
        f.record(24, 0, Fixture::gpu + 0x100);
        f.submit();
        f.submit();
        assert(callbacks == 1);
    }
    for (int fault = 0; fault < 7; ++fault) {
        Fixture f;
        f.record(24, fault == 4 ? -1 : 0, fault == 0 ? Fixture::guestCpu + 0x100 : Fixture::gpu + 0x100);
        if (fault == 1)
            f.ret(Op::PoolEnd, {0x438});
        if (fault == 2)
            f.ret(Op::FinalizeHandle, {123, f.handle});
        if (fault == 3) {
            f.ret(Op::PoolStorage, {0x451, Fixture::guestCpu + 0x1000, 0x4000});
            f.ret(Op::PoolInit, {0x459, 0x451}, 1);
            f.ret(Op::PoolAddress, {0x459}, Fixture::gpu);
        }
        if (fault == 5)
            f.word(Fixture::guestCpu + 0x500, 0xffff);
        if (fault == 6) {
            f.word(0x3810, 0xdead);
            f.record(24, 0, Fixture::gpu + 0x100);
        }
        f.submit();
        assert(!f.state.firstSubmitted[0]);
    }
    for (int mode = 0; mode < 4; ++mode) {
        Fixture f;
        f.record(24, 0, Fixture::gpu + 0x100);
        f.ret(Op::Begin, {f.cmd + 8});
        f.ret(mode == 3 ? Op::CopyCommands : Op::CallCommands, {f.cmd + 8, 1, 0x6000});
        f.ret(Op::End, {f.cmd + 8}, 0xc001);
        if (mode == 1 || mode == 3)
            f.ret(Op::FinalizeHandle, {123, f.handle});
        if (mode == 2)
            f.record(24, 0, Fixture::gpu + 0x100);
        f.word(0x6000, 0xc001);
        f.submit();
        assert(bool(f.state.firstSubmitted[0]) == (mode == 0 || mode == 3));
    }
    std::cout << "3 indexed sprite formats, 7 invalid bindings, 4 nested command lifetime cases passed\n";
}
