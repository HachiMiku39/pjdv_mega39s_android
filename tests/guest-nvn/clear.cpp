#include "../../app/src/main/cpp/GuestClearTimeline.hpp"
#include <cassert>
#include <cstring>
#include <iostream>
using T = pjdv::GuestClearTimeline;
using Op = T::Op;
struct Case {
    T t;
    std::array<uint8_t, 1024> mem{};
    T::Read read = [this](uint64_t addr, void *out, size_t bytes) {
        if (addr > mem.size() || bytes > mem.size() - addr)
            return false;
        std::memcpy(out, mem.data() + addr, bytes);
        return true;
    };
    T::Accept valid = [](uint64_t tex, uint64_t view) { return tex == 0x50 && view == 0x90; };
    T::Color wanted{.25f, .5f, .75f, 1};
    Case() {
        std::array<int32_t, 6> dims{0, 0, 0, 1280, 720, 1};
        std::memcpy(mem.data() + 32, dims.data(), 24);
        std::memcpy(mem.data() + 64, wanted.data(), 16);
    }
    void put(uint64_t a, uint64_t val) { std::memcpy(mem.data() + a, &val, 8); }
    void call(Op op, T::Args a, uint64_t ret = 0) { t.record(op, a, ret, read, valid); }
    void begin(uint64_t cmd = 1) { call(Op::Begin, {cmd}); }
    void end(uint64_t h = 22, uint64_t cmd = 1) { call(Op::End, {cmd}, h); }
    void clear(uint32_t mask = 15, uint64_t view = 0x90) { call(Op::Clear, {1, 0x50, view, 32, 64, mask}); }
    void submit(uint64_t h = 22, uint64_t q = 10) {
        put(96, h);
        auto s = t.beginSubmit({q, 1, 96}, read);
        assert(!t.take(q, 0x50));
        t.finishSubmit(s);
    }
};
int main() {
    for (int mode = 0; mode < 14; ++mode) {
        Case f;
        f.begin();
        if (mode == 1)
            f.call(Op::Unknown, {1});
        if (mode == 2)
            f.put(32, 1); // offset or partial region
        f.clear(mode == 3 ? 7 : 15, mode == 4 ? 0x30 : 0x90);
        if (mode == 5)
            f.call(Op::Unknown, {1}); // draw following the full clear invalidates it
        if (mode == 6) {
            f.call(Op::Unknown, {1});
            f.clear();
        }
        f.end();
        if (mode >= 7 && mode <= 10) {
            f.put(100, 22);
            f.begin(2);
            f.call(mode == 10 ? Op::Copy : Op::Call, {2, 1, 100});
            f.end(33, 2);
            if (mode >= 8)
                f.call(Op::Release, {0, 22});
            if (mode == 9) {
                f.begin();
                f.end();
            }
            f.submit(33);
        } else
            f.submit();
        if (mode == 11)
            f.call(Op::DirectWrite, {99});
        if (mode == 12)
            f.t.forget(0x50);
        if (mode == 13)
            f.submit(22, 11);
        const bool success = mode == 0 || mode == 1 || mode == 6 || mode == 7 || mode == 10;
        auto got = f.t.take(10, 0x50);
        assert(bool(got) == success);
        if (got)
            assert(*got == f.wanted);
        assert(!f.t.take(10, 0x50));
    }
    {
        Case f;
        f.begin();
        f.clear();
        f.end();
        f.put(96, 22);
        auto old = f.t.beginSubmit({10, 1, 96}, f.read);
        f.begin();
        f.clear();
        f.end();
        f.t.finishSubmit(old);
        assert(!f.t.take(10, 0x50));
    }
    {
        Case f;
        f.begin();
        f.clear();
        f.end();
        f.put(96, 22);
        auto s = f.t.beginSubmit({10, 1, 96}, f.read);
        auto r = f.t.beginSubmit({10, 1, 96}, f.read);
        f.t.finishSubmit(s);
        f.t.finishSubmit(r);
        assert(!f.t.take(10, 0x50));
    }
    for (unsigned mode = 0; mode < 8; ++mode) {
        Case f;
        f.t.disjoint = [](uint64_t w, uint64_t address, bool buffer) {
            return w == 0x50 && address == (buffer ? 0x10000 : 0x70);
        };
        f.begin();
        f.clear();
        if (mode < 2)
            f.call(Op::UploadTexture, {1, 0x9000, mode ? 0x50u : 0x70u});
        else if (mode < 5) {
            if (mode < 4)
                f.call(Op::BindTargets, {1, 1, 100, 0, mode == 2 ? 0x70u : 0x50u});
            f.call(Op::DepthWrite, {1});
        } else
            f.call(Op::CounterWrite, {1, mode == 7 ? 77u : 0x10u, mode == 6 ? 0x777u : 0x10000u});
        f.end();
        f.submit();
        assert(f.t.take(10, 0x50).has_value() == (mode == 0 || mode == 2 || mode == 5));
    }
    for (bool forget : {false, true}) {
        Case f;
        f.begin(); f.clear(); f.end();
        f.put(96, 22);
        auto s = f.t.beginSubmit({10, 1, 96}, f.read);
        if (forget) f.t.forget(0x50);
        else f.call(Op::DirectWrite, {1});
        f.t.finishSubmit(s);
        assert(!f.t.take(10, 0x50));
        f.submit();
        assert(f.t.take(10, 0x50) == f.wanted);
    }
    assert(T::named("nvnCommandBufferDispatchComputeIndirect") == Op::Unknown);
    assert(T::named("nvnCommandBufferDrawElementsBaseVertex") == Op::Unknown);
    assert(T::named("nvnCommandBufferSetTexturePool") == std::nullopt);
    std::cout << "26 command ordering, aliasing, concurrency and rejection cases passed\n";
}
