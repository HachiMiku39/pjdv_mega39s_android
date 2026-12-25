#include "pjdv_offline_notice.h"
#include <cassert>
#include <iostream>
int main() {
    using namespace PjdvOfflineNotice;
    constexpr auto title = 0x0100F3100DA46000ULL;
    constexpr auto offline = 0x00120438u;
    assert(!take());
    assert(!notify(title + 1, offline) && !notify(title, 0));
    assert(!notify(title, offline + 1) && !take());
    assert(notify(title, offline) && take() && !take());
    assert(notify(title, offline) && notify(title, offline));
    assert(take() && !take());
    std::cout << "Offline notice scope and consumption passed\n";
}
