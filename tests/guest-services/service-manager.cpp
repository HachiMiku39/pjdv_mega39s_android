#include "../../app/src/main/cpp/GuestServiceManager.hpp"
#include <algorithm>
#include <cassert>
#include <cstring>

using pjdv::GuestServiceManager;
using pjdv::SmStatus;
using Message = GuestServiceManager::Buffer;
constexpr std::array<char,4> smPort{'s','m',':',0};

void put(Message& b, size_t offset, uint32_t word) {
    for (unsigned i=0; i<4; ++i) b[offset+i] = uint8_t(word >> (8*i));
}

Message cmif(uint32_t type, uint32_t command, bool pid, const char* name = nullptr) {
    Message b{};
    const size_t header = pid ? 32 : 16;
    put(b,0,type);
    put(b,4,(type == 5 ? 8 : 10) | (pid ? 0x80000000u : 0u));
    if (pid) put(b,8,1);
    put(b,header,0x49434653);
    put(b,header+4,type == 6 ? 1 : 0);
    put(b,header+8,command);
    if (type == 6) put(b,header+12,0x13579bdf);
    if (name) std::memcpy(b.data()+header+16,name,std::strlen(name));
    return b;
}

void requireFailure(GuestServiceManager& server, uint32_t h, Message msg, SmStatus reason) {
    auto original = msg;
    assert(server.request(h,msg).status == reason);
    assert(msg == original);
}

uint32_t movedHandle(const Message& b) {
    assert(b[7] == 0x80 && b[8] == 0x20);
    return uint32_t(b[12]) | (uint32_t(b[13]) << 8) | (uint32_t(b[14]) << 16) |
           (uint32_t(b[15]) << 24);
}

struct GuestLogMemory {
    static constexpr uint64_t base = 0x7100001200;
    std::array<uint8_t,320> bytes{};
    size_t readable = bytes.size();
    static bool read(void* opaque, uint64_t address, uint8_t* dst, size_t count) {
        auto& mem = *static_cast<GuestLogMemory*>(opaque);
        if (address < base || address-base > mem.readable || count > mem.readable - (address-base))
            return false;
        std::memcpy(dst,mem.bytes.data()+(address-base),count);
        return true;
    }
};

Message logCommand(bool usePointer) {
    Message b{};
    put(b,0,0x00110004); put(b,4,8); // Command 0, X + A auto-select.
    const uint64_t address = GuestLogMemory::base;
    if (usePointer) {
        put(b,8,uint32_t(320u << 16) | uint32_t((address >> 32 & 15) << 12) |
                uint32_t((address >> 36 & 63) << 6));
        put(b,12,uint32_t(address));
    } else {
        put(b,16,320); put(b,20,uint32_t(address));
        put(b,24,uint32_t((address >> 32 & 15) << 28) | uint32_t((address >> 36) << 2));
    }
    put(b,32,0x49434653);
    return b;
}

void testLogService() {
    GuestServiceManager server;
    const auto manager = server.connect(smPort);
    auto reg = cmif(4,0,true);
    assert(server.request(manager,reg).status == SmStatus::Replied);
    auto get = cmif(4,1,false,"lm");
    assert(server.request(manager,get).status == SmStatus::Replied);
    const uint32_t service = movedHandle(get);
    assert(service && service != manager);
    auto openLogger = cmif(4,0,true);
    assert(server.request(service,openLogger).status == SmStatus::Replied);
    const uint32_t logger = movedHandle(openLogger);
    assert(logger && logger != manager && logger != service);
    requireFailure(server,service,cmif(4,0,false),SmStatus::InvalidMessage);
    requireFailure(server,logger,cmif(4,0,true),SmStatus::InvalidMessage);
    auto makePacket = [] {
        GuestLogMemory packet;
        packet.bytes[16] = 7; packet.bytes[18] = 1;
        packet.bytes[20] = 0x28; packet.bytes[21] = 1; // 296 payload bytes.
        return packet;
    };
    auto packet = makePacket();
    for (bool usePointer : {false,true}) {
        auto msg = logCommand(usePointer);
        assert(server.request(logger,msg,&packet,GuestLogMemory::read).status==SmStatus::Replied);
        assert(msg[16]=='S' && msg[18]=='C' && msg[19]=='O');
    }
    assert(server.logPackets() == 2);
    auto masked = logCommand(false);
    auto both = masked;
    put(both,8,320u << 16); put(both,12,1);
    requireFailure(server,logger,both,SmStatus::InvalidMessage);
    for (unsigned test=0; test<4; ++test) {
        auto malformed = makePacket();
        if (test == 0) malformed.readable -= 1;
        if (test == 1) malformed.bytes[20] -= 1;
        if (test == 2) malformed.bytes[16] = 0x83;
        if (test == 3) malformed.bytes[18] = 6;
        auto msg = logCommand(false);
        auto original = msg;
        assert(server.request(logger,msg,&malformed,GuestLogMemory::read).status==SmStatus::InvalidMessage);
        assert(msg == original && server.logPackets() == 2);
    }
    Message closeRequest{};
    put(closeRequest,0,2);
    auto broken = closeRequest;
    put(broken,4,1);
    requireFailure(server,service,broken,SmStatus::InvalidMessage);
    requireFailure(server,service,closeRequest,SmStatus::SessionClosed);
    requireFailure(server,service,openLogger,SmStatus::SessionClosed);
    assert(server.close(service) && server.close(manager));
    auto final = logCommand(true);
    assert(server.request(logger,final,&packet,GuestLogMemory::read).status==SmStatus::Replied);
    assert(server.close(logger));
    requireFailure(server,logger,logCommand(true),SmStatus::InvalidHandle);
}

int main() {
    testLogService();
    GuestServiceManager server;
    assert(!server.connect({'s','m',':','x'}));
    assert(!server.connect({'s','m',0,0}));
    const uint32_t h = server.connect(smPort);
    assert(h);
    requireFailure(server,0,cmif(4,0,true),SmStatus::InvalidHandle);
    requireFailure(server,h,cmif(4,1,false,"fsp-srv"),SmStatus::InvalidMessage);

    Message size = cmif(5,3,false);
    assert(server.request(h,size).status == SmStatus::Replied);
    Message expected{};
    put(expected,4,9); put(expected,16,0x4f434653);
    assert(size == expected);

    Message reg = cmif(6,0,true);
    // Other bytes left in TLS must not leak back in the response.
    reg.back()=0xce;
    assert(server.request(h,reg).status == SmStatus::Replied);
    expected.fill(0);
    put(expected,4,8); put(expected,16,0x4f434653); put(expected,28,0x13579bdf);
    assert(reg == expected);
    requireFailure(server,h,cmif(4,0,true),SmStatus::InvalidMessage);
    auto get = cmif(4,1,false,"fsp-pr");
    const auto before = get;
    auto unavailable = server.request(h,get);
    assert(unavailable.status==SmStatus::ServiceUnavailable && unavailable.command==1);
    assert(std::strcmp(unavailable.service.data(),"fsp-pr")==0 && get == before);
    get = cmif(4,1,false,"appletOE");
    assert(std::strcmp(server.request(h,get).service.data(),"appletOE")==0);
    requireFailure(server,h,cmif(4,2,false),SmStatus::UnsupportedRequest);
    requireFailure(server,h,cmif(5,0,false),SmStatus::UnsupportedRequest);

    for (const char* name : {"", "fs\n", "../save"}) {
        requireFailure(server,h,cmif(4,1,false,name),SmStatus::InvalidMessage);
    }
    auto padded = cmif(4,1,false,"fs"); padded[36]='s';
    requireFailure(server,h,padded,SmStatus::InvalidMessage);
    for (const uint32_t flags : {2u, 4u, 62u, 63u, 0x400u, 0x8000000au}) {
        auto malformed = cmif(4,1,false,"sm:m"); put(malformed,4,flags);
        requireFailure(server,h,malformed,SmStatus::InvalidMessage);
    }
    auto bad = cmif(4,1,false,"vi:u"); put(bad,16,0);
    requireFailure(server,h,bad,SmStatus::InvalidMessage);
    bad = cmif(4,0,true); put(bad,8,3);
    requireFailure(server,h,bad,SmStatus::InvalidMessage);
    bad = cmif(4,0,true); put(bad,0,0x10004);
    requireFailure(server,h,bad,SmStatus::InvalidMessage);
    assert(server.close(h) && !server.close(h));
    requireFailure(server,h,cmif(4,0,true),SmStatus::InvalidHandle);

    const uint32_t other = server.connect(smPort);
    assert(h != other);
    Message tiny{};
    put(tiny,0,16); put(tiny,4,0x80000000u); put(tiny,8,1);
    assert(server.request(other,tiny).status==SmStatus::Replied);
    expected.fill(0); put(expected,4,1); assert(tiny==expected);
    tiny.fill(0); put(tiny,0,17); put(tiny,4,2); std::memcpy(tiny.data()+8,"set:sys",7);
    auto lookup = server.request(other,tiny);
    assert(lookup.status==SmStatus::ServiceUnavailable && std::strcmp(lookup.service.data(),"set:sys")==0);
    assert(server.close(other));

    std::array<uint32_t,8> handles{};
    for (auto& handle : handles) {
        handle = server.connect(smPort);
        assert(handle && std::count(handles.begin(),handles.end(),handle)==1);
    }
    assert(!server.connect(smPort));
    for (auto handle : handles) assert(server.close(handle));
}
