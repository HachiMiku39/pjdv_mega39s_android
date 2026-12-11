#pragma once
#define VK_USE_PLATFORM_ANDROID_KHR
#include <android/native_window.h>
#include <vulkan/vulkan.h>
#include <array>
#include <functional>
#include "PipelineDiskCache.h"
#include "GuestWindowImages.h"
#include "GuestDisplayReceipt.h"
#include <memory>
#include <cstdint>
#include <stdexcept>
#include <string>
#include <vector>

struct VkFailure : std::runtime_error {
    VkResult result;
    VkFailure(const char* operation, VkResult result);
};

struct CacheProgress {
    std::string state = "waiting";
    unsigned done = 0;
    unsigned total = 2;  // Scene + preferred presentation format; other surface formats are discovered at runtime.
    bool busy = false;
    size_t bytes = 0;
};

using CacheUpdate = std::function<void(const CacheProgress&, const VkPhysicalDeviceProperties&, bool)>;

class Renderer {
public:
    Renderer(std::string cacheDir, std::string sourceIdentity, bool automatic, bool manual, bool suppress,
             CacheUpdate progress);
    ~Renderer();
    void clearCache();
    void prepareScene();
    void autoCache(bool value);
    void attach(ANativeWindow* window, uint32_t width, uint32_t height);
    VkResult detach();
    void reset();
    bool draw(float seconds);
    GuestWindowImages::Ticket submitGuestWindowTexture(uint32_t index, GuestWindowImages::Encode encode);
    bool presentGuestWindowTexture(GuestWindowImages::Ticket ticket,GuestDisplayReceipt receipt={});
    bool pollGuestDisplayRead();
    void retireGuestWindow();
    void transitionGuestCache(bool entering);
    bool submitIsolatedGuestDraw(uint32_t index, GuestWindowImages::Encode encode);
    VkExtent2D extent{};
    VkPhysicalDeviceProperties properties{};
    bool validation = false;

private:
    GuestDisplayReceipt guestDisplayRead;
    PipelineDiskCache disk;
    std::string sourceIdentity;
    bool automatic, manual, suppressed = false, dirty = false, guestActive = false;
    struct OutputVariant { VkFormat format; VkRenderPass pass; VkPipeline pipeline; };
    std::vector<OutputVariant> outputVariants;
    void prepareOutput(VkFormat format);
    CacheUpdate progress;
    CacheProgress cacheStatus;
    VkPipelineCache cache{};
    void openCache();
    void persistCache();
    VkInstance instance{};
    VkDebugUtilsMessengerEXT messenger{};
    VkPhysicalDevice gpu{};
    bool chosenOffscreen=false;
    VkSurfaceKHR surface{};
    VkDevice device{};
    VkQueue queue{};
    uint32_t family{};
    VkCommandPool pool{};
    VkCommandBuffer command{};
    VkFence done{};
    VkSemaphore acquired{};

    std::unique_ptr<GuestWindowImages> guestWindow, isolatedDrawTarget;
    bool guestBcEnabled=false;
    VkImageView sampledView{};
    void bindPresentationView(VkImageView view);
    bool drawFrame(float seconds, const GuestWindowImages::Ticket* guest, VkImageView source);
    VkImage scene{};
    VkDeviceMemory memory{};
    VkImageView sceneView{};
    VkSampler sampler{};
    VkDescriptorSetLayout descriptors{};
    VkDescriptorPool descriptorPool{};
    VkDescriptorSet set{};
    VkPipelineLayout layout{};
    VkRenderPass scenePass{}, outputPass{};
    VkPipeline scenePipeline{}, outputPipeline{};
    VkFramebuffer sceneFramebuffer{};
    VkSwapchainKHR chain{};
    std::vector<VkImageView> views;
    std::vector<VkFramebuffer> framebuffers;
    std::vector<VkSemaphore> presented;
    std::array<float,4> orientation{1,0,0,1};
    VkViewport viewport{};

    void createInstance();
    void createDevice();
    void createScene();
    void createChain(uint32_t width, uint32_t height);
    VkPipeline createPipeline(VkRenderPass pass, bool present);
    VkRenderPass createPass(VkFormat format, VkImageLayout final);
    VkImageView createView(VkImage image, VkFormat format);
    VkFramebuffer createFrame(VkRenderPass pass, VkImageView view, VkExtent2D size);
};
