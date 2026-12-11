#pragma once

#include <vulkan/vulkan.h>
#include <cstdint>
#include <string>
#include <vector>

// One bounded, replaceable driver cache per app. A generation prevents writes by
// a retired renderer after another session cleared the cache or changed identity.
class PipelineDiskCache {
public:
    explicit PipelineDiskCache(std::string directory);
    static constexpr size_t maxBlob = 32 * 1024 * 1024;
    std::vector<uint8_t> load(const std::string& identity, const VkPhysicalDeviceProperties& gpu,
                              std::string& state);
    bool save(const std::vector<uint8_t>& blob, const VkPhysicalDeviceProperties& gpu);
    bool clear();
    static bool validHeader(const std::vector<uint8_t>& blob, const VkPhysicalDeviceProperties& gpu);
private:
    std::string directory, path, identity;
    uint64_t generation = 0;
};
