#include "PipelineDiskCache.h"
#include <cassert>
#include <csignal>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <sys/resource.h>

namespace fs=std::filesystem;
int main(int argc, char** argv) {
    assert(argc==2);
    const std::string root=argv[1], key="app-v1|host/1|vendor42|driver77|source-fingerprint";
    fs::create_directories(root);
    VkPhysicalDeviceProperties gpu{};
    gpu.vendorID=42; gpu.deviceID=31; gpu.driverVersion=77;
    for (unsigned i=0;i<VK_UUID_SIZE;++i) gpu.pipelineCacheUUID[i]=static_cast<uint8_t>(i*13);
    std::vector<uint8_t> data(512,42);
    auto put=[&](int at,uint32_t value){ for (int i=0;i<4;++i) data[at+i]=value>>(8*i); };
    put(0,32); put(4,1); put(8,gpu.vendorID); put(12,gpu.deviceID);
    std::memcpy(data.data()+16,gpu.pipelineCacheUUID,VK_UUID_SIZE);
    std::string status;
    PipelineDiskCache cold(root);
    assert(cold.load(key,gpu,status).empty() && status=="cold");
    assert(cold.save(data,gpu));
    PipelineDiskCache warm(root);
    assert(warm.load(key,gpu,status)==data && status=="restored");

    for (const auto& alternate : {"app-v2", "driver78", "different-final-shaders"}) {
        PipelineDiskCache foreign(root);
        assert(foreign.load(key+"|"+alternate,gpu,status).empty() && status=="mismatch");
    }
    for(int i=0;i<3;++i) {
        auto fake=gpu;
        if (i==0) ++fake.deviceID;
        if (i==1) ++fake.vendorID;
        if (i==2) ++fake.pipelineCacheUUID[0];
        assert(warm.load(key,fake,status).empty() && status=="corrupt");
    }
    assert(warm.load(key,gpu,status)==data);

    const auto path=fs::path(root)/"pjdv-vulkan-v2.bin";
    {
        std::fstream stream(path,std::ios::binary|std::ios::in|std::ios::out);
        stream.seekp(-3,std::ios::end); stream.put(char(127));
    }
    assert(warm.load(key,gpu,status).empty() && status=="corrupt");
    assert(warm.save(data,gpu));
    // Force an actual short filesystem write after the envelope. The old blob must survive.
    struct rlimit saved{}, limited{};
    assert(getrlimit(RLIMIT_FSIZE,&saved)==0);
    limited=saved; limited.rlim_cur=64;
    const auto oldSignal=std::signal(SIGXFSZ,SIG_IGN);
    assert(setrlimit(RLIMIT_FSIZE,&limited)==0);
    assert(!warm.save(data,gpu));
    assert(setrlimit(RLIMIT_FSIZE,&saved)==0);
    std::signal(SIGXFSZ,oldSignal);
    assert(warm.load(key,gpu,status)==data);
    assert(std::distance(fs::directory_iterator(root),fs::directory_iterator{})==1);
    auto badHeader=data;
    badHeader[0]=31;
    assert(!warm.save(badHeader,gpu));
    assert(warm.load(key,gpu,status)==data);
    fs::resize_file(path,18);
    assert(warm.load(key,gpu,status).empty() && status=="corrupt");
    fs::resize_file(path,PipelineDiskCache::maxBlob+1024);
    assert(warm.load(key,gpu,status).empty() && status=="corrupt");
    assert(warm.save(data,gpu));
    assert(warm.clear());
    assert(!cold.save(data,gpu) && !warm.save(data,gpu));
    assert(!fs::exists(path));
    assert(warm.load(key,gpu,status).empty() && status=="cold");
    assert(warm.save(data,gpu));
    std::cout << "PASS: cold, restore, source/version/driver mismatch, vendor/device/UUID mismatch, "
                 "same-size corruption, filesystem short-write recovery, oversize, clear, stale writer\n";
}
