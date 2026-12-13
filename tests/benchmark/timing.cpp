#include "../../tools/eden/pjdv_timing.h"
#include <cassert>
#include <thread>
int main() {
    using namespace PjdvTiming;
    begin();
    const auto old = active.load();
    append(old, 100);
    assert(finish() == std::vector<std::int64_t>{100});
    begin();
    std::thread late([&] { for(int i=0; i<5000; ++i) append(old, i); });
    append(active.load(), 200);
    late.join();
    assert(finish() == std::vector<std::int64_t>{200});
    begin();
    for(int i=0; i<=32768; ++i) append(active.load(), i+1);
    assert(finish().empty());
    begin();
    append(active.load(), 1);
    append(active.load(), 0);
    assert(finish().empty());
}
