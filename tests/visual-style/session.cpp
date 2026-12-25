#include "pjdv_style_session.h"
#include <atomic>
#include <cassert>
#include <iostream>
#include <thread>
#include <vector>

int main() {
    using namespace PjdvStyle;
    Session session;
    session.configure(2, "old");
    auto old = session.current();
    session.configure(0, "");
    assert(!session.publish(old, Result::HD));
    assert(session.status() == Result::Off);
    session.configure(2, "new");
    assert(session.publish(session.current(), Result::ModStage));
    assert(!session.publish(old, Result::InvalidHD));
    assert(session.status() == Result::ModStage);
    session.configure(3, "invalid");
    assert(session.current().mode == 0 && session.current().path.empty());

    std::vector<std::thread> readers;
    std::atomic<bool> stop{false};
    for (int i = 0; i < 4; ++i) readers.emplace_back([&] {
        while (!stop.load()) {
            const auto snapshot = session.current();
            assert(snapshot.path == (snapshot.mode == 2 ? "stage" : ""));
            if (!snapshot.mode) continue;
            const auto result = snapshot.mode == 1 ? Result::Material : Result::HD;
            session.publish(snapshot, result);
        }
    });
    for (int i = 0; i < 30000; ++i) {
        session.configure(i%3, "stage");
        const auto result = session.status();
        assert(result == Result::Off || static_cast<int>(result) == i%3);
    }
    stop.store(true);
    for (auto& reader : readers) reader.join();
    std::cout << "Session isolation and concurrent publication passed\n";
}
