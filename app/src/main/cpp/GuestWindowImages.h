#pragma once

#include <array>
#include <cstdint>
#include <functional>
#include <stdexcept>
#include <string>
#include <vulkan/vulkan.h>

struct GuestWindowError : std::runtime_error {
    VkResult status;
    GuestWindowError(VkResult status, const char *what) : std::runtime_error(what), status(status) {}
};

// The original title registers two 1280x720 NVN_FORMAT_RGBA8 window textures.
// Every method runs on the graphics worker that owns this Vulkan queue.
class GuestWindowImages {
  public:
    struct Target {
        VkDevice device;
        VkCommandBuffer commands;
        VkImage image;
        VkImageView view;
        VkExtent2D extent;
        VkPhysicalDevice gpu;
        bool bcEnabled;
        Target(const Target&) = delete;
        Target& operator=(const Target&) = delete;
        VkResult createGraphicsPipeline(const VkGraphicsPipelineCreateInfo& info,VkPipeline* pipeline) const;
      private:
        friend class GuestWindowImages;
        Target(VkDevice d,VkCommandBuffer c,VkImage i,VkImageView v,VkExtent2D e,VkPhysicalDevice g,
               bool bc,VkPipelineCache cache,bool* dirty)
            : device(d),commands(c),image(i),view(v),extent(e),gpu(g),bcEnabled(bc),
              pipelineCache(cache),cacheDirty(dirty) {}
        // Borrowed only for the synchronous Encode invocation on the device's graphics worker.
        VkPipelineCache pipelineCache;
        bool* cacheDirty;
    };
    // Encode the translated guest writes, keeping the image in COLOR_ATTACHMENT_OPTIMAL
    // on entry/return. Capture owners of referenced Vulkan objects by value: the callback
    // remains alive until its submission fence signals. False discards the recording.
    using Encode = std::function<bool(const Target &)>;
    struct Ticket {
        uint64_t window = 0;
        uint64_t submission = 0;
        uint32_t index = 0;
        explicit operator bool() const { return submission != 0; }
    };

    GuestWindowImages(VkPhysicalDevice gpu, VkDevice device, VkQueue queue, uint32_t family, bool bcEnabled=false);
    ~GuestWindowImages();
    GuestWindowImages(const GuestWindowImages &) = delete;
    GuestWindowImages &operator=(const GuestWindowImages &) = delete;

    static Encode completeClear(const std::array<float,4> &color);
    Ticket submit(uint32_t index, Encode encode,VkPipelineCache cache=VK_NULL_HANDLE,bool* cacheDirty=nullptr);
    VkImageView readyView(VkDevice consumerDevice, VkQueue consumerQueue, Ticket ticket) const;
    void consumed(Ticket ticket);
    static constexpr VkExtent2D extent{1280, 720};

  private:
    struct Slot {
        VkImage image{};
        VkDeviceMemory memory{};
        VkImageView view{};
        VkCommandBuffer command{};
        VkFence written{};
        uint64_t sequence{};
        bool pending = false;
        bool writeInFlight = false;
        Encode resources;
    };
    VkPhysicalDevice gpu;
    VkDevice device;
    VkQueue queue;
    VkCommandPool pool{};
    uint64_t window;
    bool bcEnabled;
    std::array<Slot, 2> slots{};
    void create(Slot &slot);
    void destroy(Slot &slot);
    bool owns(Ticket ticket) const;
};
