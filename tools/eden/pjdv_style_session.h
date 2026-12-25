#pragma once
#include <cstdint>
#include <mutex>
#include <string>
#include <utility>

namespace PjdvStyle {
enum class Result : int { Off, Material, HD, ModStage, StockMismatch, InvalidHD, InvalidArgs, Failed };
struct Selection {
    int mode{};
    std::string path;
    std::uint64_t generation{};
};

// Mounting can outlive a configuration. Only publish the result to its own session.
class Session {
    mutable std::mutex lock;
    Selection config;
    Result result{Result::Off};

public:
    void configure(int mode, std::string path) {
        std::scoped_lock guard(lock);
        config = {mode == 1 || mode == 2 ? mode : 0, mode == 2 ? std::move(path) : std::string{},
                  config.generation + 1};
        result = Result::Off;
    }
    Selection current() const {
        std::scoped_lock guard(lock);
        return config;
    }
    bool publish(const Selection& request, Result value) {
        std::scoped_lock guard(lock);
        if (!request.mode || config.generation != request.generation) return false;
        result = value;
        return true;
    }
    Result status() const {
        std::scoped_lock guard(lock);
        return result;
    }
};
}
