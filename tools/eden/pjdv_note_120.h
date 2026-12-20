// Read-only active note snapshot reader and 2D draw probe state for JP 1.0.9.
// Never writes to guest memory or modifies gameplay clock, input, audio, judgement, or saves.
#pragma once
#include <array>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <mutex>

namespace PjdvNotes {

inline constexpr std::uint64_t kJp109GameOffset = 0x4d2b63b0ULL;
inline constexpr std::uint64_t kJp109PvOffset = 0x4d285788ULL;
inline constexpr std::uint64_t kJp109ChartToUIOffset = 0x4d2b35f8ULL;
inline constexpr std::uint64_t kJp109FlightSigOffset = 0x1b0ae0ULL;
inline constexpr std::uint64_t kJp109ConvertSigOffset = 0x1a4500ULL;
inline constexpr std::uint64_t kJp109ClockOffset = 0x13290ULL;
inline constexpr std::uint64_t kJp109ListHeadOffset = 0x20ULL;
inline constexpr std::uint64_t kJp109ListBaseOffset = 0x28ULL;
inline constexpr std::uint64_t kJp109NoteStride = 0x4c8ULL;
inline constexpr std::size_t kMaxNotes = 64;

inline constexpr std::array<std::uint8_t, 16> kJp109FlightSig = {
    0x80, 0x06, 0x54, 0x2d, 0x25, 0x40, 0x21, 0x1e,
    0x82, 0x0e, 0x51, 0x2d, 0x61, 0x38, 0x21, 0x1e,
};
inline constexpr std::array<std::uint8_t, 16> kJp109ConvertSig = {
    0xe0, 0x01, 0x00, 0xb4, 0xc1, 0x01, 0x00, 0xb4,
    0x68, 0x88, 0x26, 0xf0, 0x08, 0xe1, 0x17, 0x91,
};

struct Note {
    std::uint32_t slot{};
    std::uint32_t sequence{};
    std::uint32_t kind{};
    std::uint32_t targetAET{};
    std::uint32_t buttonAET{};
    float remaining{};
    float duration{};
    float amplitude{};
    float frequency{};
    float phase{};
    float anchor[2]{};
    float center[2]{};
    float velocity[2]{};
    float waveAxis[2]{};
    float previousWave[2]{};
    std::int64_t appearTime{};
    std::uint32_t flags{};
    std::uint32_t grade{};
};

struct Snapshot {
    std::uint64_t sourceFrame{};
    double songSeconds{};
    float chartToUI[2]{};
    std::uint32_t count{};
    std::uint32_t paused{};
    Note notes[kMaxNotes]{};
};

// Exact flight function matching Switch-iOS / Mac pjdv_note_snapshot.h.
inline bool positionAt(const Note& n, double dt, float xy[2]) {
    if (!xy || !std::isfinite(dt) || dt < 0.0 || dt > 1.0 / 30.0 ||
        !(n.duration > 0.0f) || !std::isfinite(n.duration) ||
        !std::isfinite(n.remaining) || n.remaining < dt) {
        return false;
    }
    if (dt == 0.0) {
        xy[0] = n.center[0];
        xy[1] = n.center[1];
        return std::isfinite(xy[0]) && std::isfinite(xy[1]);
    }
    const float t = static_cast<float>(dt) / n.duration;
    const float phase = n.phase + t * n.frequency;
    const float wave = std::sin(phase * 0.01745329238474369f) * n.amplitude;
    for (unsigned i = 0; i < 2; ++i) {
        xy[i] = (n.center[i] - n.previousWave[i]) + (t * n.velocity[i] + wave * n.waveAxis[i]);
    }
    return std::isfinite(xy[0]) && std::isfinite(xy[1]);
}

using GuestReadFn = bool (*)(void* ctx, std::uint64_t vaddr, void* dest, std::size_t size);

inline std::atomic<bool> enabled{false};
// One-shot read-only note + 2D draw probe: 0=off, 1=armed, 2=capturing, 3=done
inline std::atomic<int> probeState{0};
inline std::atomic<std::uint32_t> probeDrawCount{0};
inline std::atomic<bool> buildIdMatch{false};
inline std::atomic<std::uint64_t> mainBase{0};
inline std::atomic<int> sigStatus{0}; // 0=unchecked, 1=ok, -1=mismatch
inline std::atomic<std::uint64_t> validSnapshots{0};
inline std::atomic<std::uint32_t> activeNoteCount{0};
inline std::atomic<std::uint32_t> lastPaused{1};
inline std::atomic<std::uint32_t> lastClockBits{0};
inline std::atomic<std::uint64_t> frameSeq{0};

inline std::mutex readerMutex;
inline GuestReadFn readerFn = nullptr;
inline void* readerCtx = nullptr;

inline std::mutex snapshotMutex;
inline Snapshot latestSnapshot{};
inline bool hasLatestSnapshot = false;
inline double lastClock = -1.0;
inline std::uint64_t lastSampleFrame = 0;

inline void setGuestReader(GuestReadFn fn, void* ctx) {
    std::lock_guard lock(readerMutex);
    readerFn = fn;
    readerCtx = ctx;
}

inline void setMainModule(bool isJp109, std::uint64_t baseAddr) {
    buildIdMatch.store(isJp109, std::memory_order_relaxed);
    mainBase.store(baseAddr, std::memory_order_release);
    sigStatus.store(0, std::memory_order_relaxed);
    activeNoteCount.store(0, std::memory_order_relaxed);
    lastPaused.store(1, std::memory_order_relaxed);
    std::lock_guard lock(snapshotMutex);
    hasLatestSnapshot = false;
    latestSnapshot = {};
    lastClock = -1.0;
    lastSampleFrame = 0;
}

inline void resetSnapshot() {
    activeNoteCount.store(0, std::memory_order_relaxed);
    lastPaused.store(1, std::memory_order_relaxed);
    std::lock_guard lock(snapshotMutex);
    hasLatestSnapshot = false;
    latestSnapshot = {};
    lastClock = -1.0;
}

inline bool copyLatestSnapshot(Snapshot& out) {
    std::lock_guard lock(snapshotMutex);
    if (!hasLatestSnapshot) return false;
    out = latestSnapshot;
    return true;
}

// Read-only sample from JP 1.0.9 guest memory. Returns true if a valid active snapshot was published.
inline bool sampleFromGuest(std::uint64_t sourceFrame, Snapshot* outDebug = nullptr) {
    if (!buildIdMatch.load(std::memory_order_relaxed)) return false;
    const std::uint64_t base = mainBase.load(std::memory_order_acquire);
    if (base == 0) return false;

    GuestReadFn fn = nullptr;
    void* ctx = nullptr;
    {
        std::lock_guard lock(readerMutex);
        fn = readerFn;
        ctx = readerCtx;
    }
    if (!fn) return false;

    auto read = [&](std::uint64_t addr, void* dst, std::size_t sz) -> bool {
        return fn(ctx, addr, dst, sz);
    };

    int sig = sigStatus.load(std::memory_order_relaxed);
    if (sig == -1) return false;
    if (sig == 0) {
        std::array<std::uint8_t, 16> flight{};
        std::array<std::uint8_t, 16> convert{};
        if (!read(base + kJp109FlightSigOffset, flight.data(), flight.size()) ||
            !read(base + kJp109ConvertSigOffset, convert.data(), convert.size())) {
            return false;
        }
        if (flight != kJp109FlightSig || convert != kJp109ConvertSig) {
            sigStatus.store(-1, std::memory_order_relaxed);
            resetSnapshot();
            return false;
        }
        sigStatus.store(1, std::memory_order_relaxed);
    }

    const std::uint64_t game = base + kJp109GameOffset;
    std::uint8_t gameActive = 0;
    std::uint8_t pv[2]{};
    float clock = 0.0f;
    if (!read(game, &gameActive, 1) ||
        !read(base + kJp109PvOffset, pv, 2) ||
        !read(game + kJp109ClockOffset, &clock, sizeof(clock))) {
        resetSnapshot();
        return false;
    }

    std::uint32_t clockBits = 0;
    std::memcpy(&clockBits, &clock, sizeof(clockBits));
    lastClockBits.store(clockBits, std::memory_order_relaxed);

    if (!gameActive || !pv[0] || pv[1] || !std::isfinite(clock)) {
        resetSnapshot();
        return false;
    }

    Snapshot s{};
    s.sourceFrame = sourceFrame;
    s.songSeconds = static_cast<double>(clock);
    s.paused = 0;
    if (!read(base + kJp109ChartToUIOffset, s.chartToUI, sizeof(s.chartToUI)) ||
        !std::isfinite(s.chartToUI[0]) || !std::isfinite(s.chartToUI[1]) ||
        !(s.chartToUI[0] > 0.0f) || !(s.chartToUI[1] > 0.0f)) {
        resetSnapshot();
        return false;
    }

    const std::uint64_t first = game + kJp109ListBaseOffset;
    std::uint64_t next = 0;
    if (!read(game + kJp109ListHeadOffset, &next, sizeof(next))) {
        resetSnapshot();
        return false;
    }

    std::uint64_t seen = 0;
    while (next != 0) {
        if (next < first) return false;
        const std::uint64_t offset = next - first;
        if (offset >= kMaxNotes * kJp109NoteStride || (offset % kJp109NoteStride) != 0 ||
            s.count >= kMaxNotes) {
            return false;
        }
        const unsigned slot = static_cast<unsigned>(offset / kJp109NoteStride);
        const std::uint64_t bit = (std::uint64_t{1} << slot);
        if (seen & bit) return false;
        seen |= bit;

        Note& v = s.notes[s.count++];
        v.slot = slot;
        std::uint64_t linkNext = 0;
        std::uint32_t aets[2]{};
        float timing[4]{};
        float geom[10]{};
        if (!read(next + 0x08, &linkNext, sizeof(linkNext)) ||
            !read(next + 0x14, &v.kind, sizeof(v.kind)) ||
            !read(next + 0x18, &v.remaining, sizeof(v.remaining)) ||
            !read(next + 0x20, timing, sizeof(timing)) ||
            !read(next + 0x70, aets, sizeof(aets)) ||
            !read(next + 0x80, geom, sizeof(geom)) ||
            !read(next + 0x474, &v.grade, sizeof(v.grade)) ||
            !read(next + 0x490, &v.flags, sizeof(v.flags)) ||
            !read(next + 0x4b0, &v.appearTime, sizeof(v.appearTime)) ||
            !read(next + 0x4c0, &v.sequence, sizeof(v.sequence))) {
            return false;
        }
        v.duration = timing[0];
        v.amplitude = timing[1];
        v.frequency = timing[2];
        v.phase = timing[3];
        v.targetAET = aets[0];
        v.buttonAET = aets[1];
        std::memcpy(v.anchor, geom + 0, 8);
        std::memcpy(v.center, geom + 2, 8);
        std::memcpy(v.velocity, geom + 4, 8);
        std::memcpy(v.waveAxis, geom + 6, 8);
        std::memcpy(v.previousWave, geom + 8, 8);
        next = linkNext;
    }

    {
        std::lock_guard lock(snapshotMutex);
        if (lastSampleFrame > 0 && (sourceFrame < lastSampleFrame || static_cast<double>(clock) < lastClock - 0.05)) {
            hasLatestSnapshot = false;
            lastClock = static_cast<double>(clock);
            lastSampleFrame = sourceFrame;
            activeNoteCount.store(0, std::memory_order_relaxed);
            lastPaused.store(1, std::memory_order_relaxed);
            return false;
        }
        latestSnapshot = s;
        hasLatestSnapshot = true;
        lastClock = static_cast<double>(clock);
        lastSampleFrame = sourceFrame;
    }
    validSnapshots.fetch_add(1, std::memory_order_relaxed);
    activeNoteCount.store(s.count, std::memory_order_relaxed);
    lastPaused.store(0, std::memory_order_relaxed);
    if (outDebug) *outDebug = s;
    return true;
}

inline float lastClockSeconds() {
    const std::uint32_t bits = lastClockBits.load(std::memory_order_relaxed);
    float v = 0.0f;
    std::memcpy(&v, &bits, sizeof(v));
    return v;
}

// Verified JP 1.0.9 moving sprite roles (exact UV & size from Switch-iOS note_sprite_roles.h).
// Physical guest UI vertices render at 2/3 on the 1280x720 UI projection.
struct SpriteRole {
    float uv[4];
    int kind;
    int width;
    int height;
    int anchorX;
    int anchorY;
};

inline constexpr std::array<SpriteRole, 16> kMovingRoles = {{
    {{0.9501953125f, 0.18359375f, 0.9990234375f, 0.2294921875f}, 0, 100, 94, 3, -1},   // BUTTON_XBTN
    {{0.919921875f,  0.6259765625f, 0.99609375f, 0.6650390625f}, 3, 78, 80, 3, 4},     // BUTTON_YBTN
    {{0.8837890625f, 0.400390625f, 0.9306640625f, 0.4482421875f}, 1, 96, 98, 3, 4},    // BUTTON_ABTN
    {{0.736328125f,  0.123046875f, 0.8203125f, 0.1669921875f}, 2, 86, 90, 2, 4},       // BUTTON_BBTN
    {{0.8583984375f, 0.0625f, 0.919921875f, 0.185546875f}, 0, 126, 126, 0, -6},        // BUTTON_SDW_XBTN
    {{0.9228515625f, 0.0625f, 0.984375f, 0.185546875f}, 3, 126, 126, 0, 0},            // BUTTON_SDW_YBTN
    {{0.638671875f,  0.4921875f, 0.76171875f, 0.73828125f}, 1, 126, 126, 0, 0},        // BUTTON_SDW_ABTN
    {{0.380859375f,  0.4921875f, 0.50390625f, 0.73828125f}, 2, 126, 126, 0, 0},        // BUTTON_SDW_BBTN
    {{0.73046875f,   0.82421875f, 0.9375f, 0.99609375f}, 16, 106, 88, 9, -11},         // BUTTON_SLIDE20_R
    {{0.51171875f,   0.82421875f, 0.71875f, 0.99609375f}, 15, 106, 88, -4, -11},       // BUTTON_SLIDE20_L
    {{0.6162109375f, 0.115234375f, 0.6572265625f, 0.1455078125f}, 16, 84, 62, -1, 5},  // BUTTON_SLD25_R
    {{0.5732421875f, 0.115234375f, 0.6142578125f, 0.1455078125f}, 15, 84, 62, 7, 5},   // BUTTON_SLD25_L
    {{0.5185546875f, 0.064453125f, 0.5849609375f, 0.177734375f}, 15, 136, 116, -5, -13}, // BUTTON_SDW_SLD_M03_L
    {{0.5185546875f, 0.064453125f, 0.5849609375f, 0.177734375f}, 16, 136, 116, 5, -13},  // BUTTON_SDW_SLD_M03_R
    {{0.9091796875f, 0.623046875f, 0.96484375f, 0.708984375f}, 15, 114, 88, 5, 2},     // BUTTON_SDW_SLD_S04_L
    {{0.9091796875f, 0.623046875f, 0.96484375f, 0.708984375f}, 16, 114, 88, -5, 2},    // BUTTON_SDW_SLD_S04_R
}};

inline bool flightUI(const Snapshot& s, const Note& n, double t, float p[2]) {
    if (!positionAt(n, t, p)) return false;
    p[0] *= s.chartToUI[0];
    p[1] *= s.chartToUI[1];
    return std::isfinite(p[0]) && std::isfinite(p[1]);
}

inline bool locateNote(const Snapshot& s, const Note& n, const float pos[2],
                       double half, float delta[2], float* error) {
    const double hi = std::fmin(1.0 / 30.0 - half, static_cast<double>(n.remaining) - half);
    float first[2]{}, last[2]{};
    if (hi < 0.001 || !flightUI(s, n, 0.0, first) || !flightUI(s, n, hi, last)) return false;
    float vx = last[0] - first[0], vy = last[1] - first[1];
    float vv = vx * vx + vy * vy;
    if (!(vv > 0.04f)) return false;
    double t = hi * std::fmin(1.0, std::fmax(0.0, static_cast<double>(((pos[0] - first[0]) * vx + (pos[1] - first[1]) * vy) / vv)));
    for (int i = 0; i < 3; ++i) {
        float p[2]{}, nearby[2]{};
        const double t2 = (t + 0.0002 <= hi) ? (t + 0.0002) : (t - 0.0002);
        if (t2 < 0.0 || !flightUI(s, n, t, p) || !flightUI(s, n, t2, nearby)) return false;
        vx = nearby[0] - p[0];
        vy = nearby[1] - p[1];
        vv = vx * vx + vy * vy;
        if (!(vv > 1e-7f)) return false;
        t = std::fmax(0.0, std::fmin(hi, t + (t2 - t) * static_cast<double>(((pos[0] - p[0]) * vx + (pos[1] - p[1]) * vy) / vv)));
    }
    float p[2]{}, mid[2]{};
    if (!flightUI(s, n, t, p) || !flightUI(s, n, t + half, mid)) return false;
    *error = std::hypot(pos[0] - p[0], pos[1] - p[1]);
    delta[0] = mid[0] - p[0];
    delta[1] = mid[1] - p[1];
    return std::isfinite(*error) && std::hypot(delta[0], delta[1]) > 0.1f;
}

// Match a single 4-vertex quad (x,y in 1280x720 UI coords, u,v in [0,1]) against the live Snapshot.
// Returns true and outputs (dx, dy) in UI pixels if uniquely matched (< 0.5 px error, > 2 px separation).
inline bool resolveQuad(const Snapshot& snap, const float xs[4], const float ys[4],
                        const float us[4], const float vs[4], double halfDt,
                        float delta[2], float* outErr = nullptr) {
    if (!delta || halfDt <= 0.0 || halfDt > 1.0 / 95.0 || snap.paused || snap.count == 0) return false;
    float loX = 1e30f, hiX = -1e30f, loY = 1e30f, hiY = -1e30f;
    float loU = 1e30f, hiU = -1e30f, loV = 1e30f, hiV = -1e30f;
    for (int i = 0; i < 4; ++i) {
        if (!std::isfinite(xs[i]) || !std::isfinite(ys[i]) || !std::isfinite(us[i]) || !std::isfinite(vs[i])) return false;
        loX = std::fmin(loX, xs[i]); hiX = std::fmax(hiX, xs[i]);
        loY = std::fmin(loY, ys[i]); hiY = std::fmax(hiY, ys[i]);
        loU = std::fmin(loU, us[i]); hiU = std::fmax(hiU, us[i]);
        loV = std::fmin(loV, vs[i]); hiV = std::fmax(hiV, vs[i]);
    }
    const float width = hiX - loX;
    const float height = hiY - loY;
    float best = 1e30f, second = 1e30f;
    float found[2]{};
    constexpr float kScale = 2.0f / 3.0f;
    for (const auto& role : kMovingRoles) {
        if (std::fabs(loU - role.uv[0]) > 0.0001f || std::fabs(loV - role.uv[1]) > 0.0001f ||
            std::fabs(hiU - role.uv[2]) > 0.0001f || std::fabs(hiV - role.uv[3]) > 0.0001f) {
            continue;
        }
        if (std::fabs(width - role.width * kScale) > 0.25f ||
            std::fabs(height - role.height * kScale) > 0.25f) {
            continue;
        }
        const float pos[2] = {
            (loX + hiX) * 0.5f - role.anchorX * kScale,
            (loY + hiY) * 0.5f - role.anchorY * kScale,
        };
        for (std::uint32_t j = 0; j < snap.count; ++j) {
            const Note& n = snap.notes[j];
            if (!n.buttonAET || (n.kind != static_cast<std::uint32_t>(role.kind) &&
                                 !(role.kind < 4 && n.kind == static_cast<std::uint32_t>(role.kind + 4)))) {
                continue;
            }
            float v[2]{}, err = 0.0f;
            if (!locateNote(snap, n, pos, halfDt, v, &err)) continue;
            if (err < best) {
                second = best;
                best = err;
                found[0] = v[0];
                found[1] = v[1];
            } else if (err < second) {
                second = err;
            }
        }
    }
    if (!(best < 0.5f && second > 2.0f)) return false;
    delta[0] = found[0];
    delta[1] = found[1];
    if (outErr) *outErr = best;
    return true;
}

// Match a flying ribbon tail (v=40, fs=0995d4af3e1fcc80) whose head vertex pair (v0, v1)
// centers on a unique active note (< 0.5 px error, > 2 px separation).
inline bool resolveRibbonHead(const Snapshot& snap, float x0, float y0, float x1, float y1,
                              double halfDt, float delta[2], float* outErr = nullptr) {
    if (!delta || halfDt <= 0.0 || halfDt > 1.0 / 95.0 || snap.paused || snap.count == 0) return false;
    if (!std::isfinite(x0) || !std::isfinite(y0) || !std::isfinite(x1) || !std::isfinite(y1)) return false;
    const float span = std::hypot(x1 - x0, y1 - y0);
    if (span < 4.0f || span > 64.0f) return false;
    const float pos[2] = {(x0 + x1) * 0.5f, (y0 + y1) * 0.5f};
    float best = 1e30f, second = 1e30f;
    float found[2]{};
    for (std::uint32_t j = 0; j < snap.count; ++j) {
        const Note& n = snap.notes[j];
        if (!n.buttonAET) continue;
        float v[2]{}, err = 0.0f;
        if (!locateNote(snap, n, pos, halfDt, v, &err)) continue;
        if (err < best) {
            second = best;
            best = err;
            found[0] = v[0];
            found[1] = v[1];
        } else if (err < second) {
            second = err;
        }
    }
    if (!(best < 0.5f && second > 2.0f)) return false;
    delta[0] = found[0];
    delta[1] = found[1];
    if (outErr) *outErr = best;
    return true;
}

inline std::atomic<std::uint64_t> extraPresented{0};
inline std::atomic<std::uint64_t> extraDropped{0};
inline std::atomic<std::uint64_t> matchedQuadsTotal{0};
inline std::atomic<std::uint64_t> matchedRibbonsTotal{0};
inline std::atomic<std::uint32_t> lastMatchedQuads{0};
inline std::atomic<std::uint32_t> lastCapturedDraws{0};
inline std::atomic<int> lastReplayStatus{0}; // 0=idle, 1=ok, negative=fallback reason

} // namespace PjdvNotes
