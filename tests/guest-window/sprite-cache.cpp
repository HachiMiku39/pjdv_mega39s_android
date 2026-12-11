// Run offscreen with the player's private sprite_pctdn shader pair and constants.
// Geometry and BC5 blocks are synthetic. No song, frames, or score are measured.
#include "../sprite-pipeline/probe.hpp"
#include "../../app/src/main/cpp/GuestSpriteGpuDraw.h"
#include "../../app/src/main/cpp/GuestSpriteShaders.h"
#include "../../app/src/main/cpp/PipelineDiskCache.h"
#include <cassert>

namespace {
auto shaders=std::make_shared<pjdv::SpriteShaders>();
template<class T> void load(const std::string& path,std::vector<T>& out) {
    std::ifstream file(path,std::ios::binary|std::ios::ate);
    const auto length=file.tellg();
    if (length<=0 || length>32768 || size_t(length)%sizeof(T)) throw std::runtime_error("Invalid private shader input");
    out.resize(size_t(length)/sizeof(T));
    file.seekg(0);
    if (!file.read(reinterpret_cast<char*>(out.data()),length)) throw std::runtime_error("Failed to read private shader");
}
}
namespace pjdv {
std::shared_ptr<const SpriteShaders> guestSpriteShaders(unsigned kind) {
    return kind==0 ? shaders : nullptr;
}
}
int main(int argc,char** argv) {
    if (argc!=3) return 2;
    const std::string base=std::string(argv[1])+"/sprite_pctdn";
    load(base+"-vs.spv",shaders->vertex);
    load(base+"-ps.spv",shaders->fragment);
    load(base+"-c1.bin",shaders->fragmentConstants);
    auto draw=std::make_shared<pjdv::GuestSpriteGeometry::Sample>();
    draw->stride=24; draw->primitive=4; draw->colorTarget=1;
    draw->indices={0,1,2}; draw->vertices.resize(72); draw->vertexConstants.resize(64);
    auto& tex=draw->textures[0].emplace();
    auto& desc=tex.binding.desc;
    desc.width=8; desc.height=8; desc.levels=2; desc.format=0x4b; desc.packaged=true;
    tex.binding.sampling.emplace(); tex.storage.resize(4096); desc.storageSize=tex.storage.size();
    Probe probe;
    probe.openDevice(true,true);
    VkPhysicalDeviceProperties properties{};
    vkGetPhysicalDeviceProperties(probe.gpuHandle,&properties);
    VkQueue queue{};
    vkGetDeviceQueue(probe.device,probe.graphicsFamily,0,&queue);
    GuestWindowImages window(probe.gpuHandle,probe.device,queue,probe.graphicsFamily,true);
    PipelineDiskCache disk(argv[2]);
    assert(disk.clear());
    std::string state;
    assert(disk.load("guest-sprite-qa",properties,state).empty());
    VkPipelineCacheCreateInfo info{VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO};
    check(vkCreatePipelineCache(probe.device,&info,nullptr,&probe.cache),"create cold cache");
    bool dirty=false;
    assert(!window.submit(0,[](const auto&){ return false; },probe.cache,&dirty) && !dirty);
    auto record=[&] {
        auto ticket=window.submit(0,pjdv::guestSpriteDraw(draw),probe.cache,&dirty);
        assert(ticket);
        check(vkQueueWaitIdle(queue),"finish sprite submission");
        window.consumed(ticket);
    };
    record(); assert(dirty);
    size_t bytes=0;
    check(vkGetPipelineCacheData(probe.device,probe.cache,&bytes,nullptr),"count cache bytes");
    assert(bytes>=32 && bytes<=PipelineDiskCache::maxBlob);
    std::vector<uint8_t> blob(bytes);
    check(vkGetPipelineCacheData(probe.device,probe.cache,&bytes,blob.data()),"get cache");
    assert(bytes<=blob.size()); blob.resize(bytes);
    const bool compatible=PipelineDiskCache::validHeader(blob,properties);
    assert(disk.save(blob,properties)==compatible);
    vkDestroyPipelineCache(probe.device,probe.cache,nullptr);
    probe.cache={}; dirty=false;
    record(); assert(!dirty); // Same window remains usable after clearing the cache.
    const auto restored=disk.load("guest-sprite-qa",properties,state);
    if (!compatible) {
        assert(restored.empty());
        std::printf("sprite draws=2, driver payload rejected (%zu bytes), uncached draw succeeded\n",bytes);
        return 0;
    }
    assert(restored==blob);
    info.initialDataSize=restored.size(); info.pInitialData=restored.data();
    check(vkCreatePipelineCache(probe.device,&info,nullptr,&probe.cache),"reopen persisted cache");
    record(); assert(dirty);
    std::printf("sprite draws=3, rejected=1, cache bytes=%zu, reloaded=%s\n",bytes,state.c_str());
}
