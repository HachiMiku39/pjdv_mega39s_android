#include "GuestWindowImages.h"
#include <algorithm>
#include <atomic>
#include <stdexcept>
#include <string>
#include <utility>

namespace {
std::atomic<uint64_t> nextWindow{1};

void require(VkResult result, const char *operation) {
    if (result != VK_SUCCESS)
        throw GuestWindowError(result, operation);
}

void transition(VkCommandBuffer cmd, VkImage image, VkImageLayout from, VkImageLayout to,
                VkPipelineStageFlags before, VkPipelineStageFlags after, VkAccessFlags srcAccess,
                VkAccessFlags dstAccess) {
    VkImageMemoryBarrier b{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    b.srcAccessMask = srcAccess;
    b.dstAccessMask = dstAccess;
    b.oldLayout = from;
    b.newLayout = to;
    b.image = image;
    b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    vkCmdPipelineBarrier(cmd, before, after, 0, 0, nullptr, 0, nullptr, 1, &b);
}
} // namespace

GuestWindowImages::GuestWindowImages(VkPhysicalDevice physical, VkDevice logical, VkQueue graphics,
                                     uint32_t family,bool allowBC)
    : gpu(physical), device(logical), queue(graphics), window(nextWindow.fetch_add(1)),bcEnabled(allowBC) {
    VkCommandPoolCreateInfo info{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    info.queueFamilyIndex = family;
    info.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    require(vkCreateCommandPool(device, &info, nullptr, &pool), "create guest window pool");
}

void GuestWindowImages::destroy(Slot &slot) {
    if (slot.written)
        vkDestroyFence(device, slot.written, nullptr);
    if (slot.command)
        vkFreeCommandBuffers(device, pool, 1, &slot.command);
    slot.resources = {};
    if (slot.view)
        vkDestroyImageView(device, slot.view, nullptr);
    if (slot.image)
        vkDestroyImage(device, slot.image, nullptr);
    if (slot.memory)
        vkFreeMemory(device, slot.memory, nullptr);
    slot = {};
}

GuestWindowImages::~GuestWindowImages() {
    // Both the title producer and the presentation reader submit to this queue.
    vkQueueWaitIdle(queue);
    for (auto &slot : slots)
        destroy(slot);
    vkDestroyCommandPool(device, pool, nullptr);
}

void GuestWindowImages::create(Slot &slot) {
    try {
        VkImageCreateInfo image{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
        image.imageType = VK_IMAGE_TYPE_2D;
        image.format = VK_FORMAT_R8G8B8A8_UNORM;
        image.extent = {extent.width, extent.height, 1};
        image.mipLevels = image.arrayLayers = 1;
        image.samples = VK_SAMPLE_COUNT_1_BIT;
        image.tiling = VK_IMAGE_TILING_OPTIMAL;
        image.usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT |
                      VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
        require(vkCreateImage(device, &image, nullptr, &slot.image), "create guest window image");
        VkMemoryRequirements req{};
        vkGetImageMemoryRequirements(device, slot.image, &req);
        VkPhysicalDeviceMemoryProperties memory{};
        vkGetPhysicalDeviceMemoryProperties(gpu, &memory);
        uint32_t type = 0;
        while (type < memory.memoryTypeCount &&
               (!(req.memoryTypeBits & (1u << type)) ||
                !(memory.memoryTypes[type].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)))
            ++type;
        if (type == memory.memoryTypeCount)
            throw GuestWindowError(VK_ERROR_FEATURE_NOT_PRESENT, "Missing guest window memory type");
        VkMemoryAllocateInfo alloc{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
        alloc.allocationSize = req.size;
        alloc.memoryTypeIndex = type;
        require(vkAllocateMemory(device, &alloc, nullptr, &slot.memory), "allocate guest window memory");
        require(vkBindImageMemory(device, slot.image, slot.memory, 0), "bind guest window memory");
        VkImageViewCreateInfo view{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
        view.image = slot.image;
        view.format = image.format;
        view.viewType = VK_IMAGE_VIEW_TYPE_2D;
        view.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        require(vkCreateImageView(device, &view, nullptr, &slot.view), "create guest window view");
        VkCommandBufferAllocateInfo commands{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
        commands.commandPool = pool;
        commands.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        commands.commandBufferCount = 1;
        require(vkAllocateCommandBuffers(device, &commands, &slot.command), "allocate guest window commands");
        VkFenceCreateInfo fence{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
        require(vkCreateFence(device, &fence, nullptr, &slot.written), "create guest window fence");
    } catch (...) {
        destroy(slot);
        throw;
    }
}

GuestWindowImages::Encode GuestWindowImages::completeClear(const std::array<float,4> &rgba) {
    return [rgba](const Target &t) {
        if(t.extent.width!=extent.width || t.extent.height!=extent.height)return false;
        transition(t.commands,t.image,VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                   VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,VK_PIPELINE_STAGE_TRANSFER_BIT,
                   VK_ACCESS_MEMORY_READ_BIT|VK_ACCESS_MEMORY_WRITE_BIT,VK_ACCESS_TRANSFER_WRITE_BIT);
        VkClearColorValue color{};std::copy(rgba.begin(),rgba.end(),color.float32);
        VkImageSubresourceRange range{VK_IMAGE_ASPECT_COLOR_BIT,0,1,0,1};
        vkCmdClearColorImage(t.commands,t.image,VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,&color,1,&range);
        transition(t.commands,t.image,VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                   VK_PIPELINE_STAGE_TRANSFER_BIT,VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                   VK_ACCESS_TRANSFER_WRITE_BIT,VK_ACCESS_COLOR_ATTACHMENT_READ_BIT|VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
        return true;
    };
}
VkResult GuestWindowImages::Target::createGraphicsPipeline(const VkGraphicsPipelineCreateInfo& info,VkPipeline* result) const {
    const auto status=vkCreateGraphicsPipelines(device,pipelineCache,1,&info,nullptr,result);
    if (status==VK_SUCCESS && pipelineCache && cacheDirty) *cacheDirty=true;
    return status;
}

GuestWindowImages::Ticket GuestWindowImages::submit(uint32_t index,Encode encode,VkPipelineCache cache,bool* cacheDirty) {
    if (index >= slots.size() || !encode)
        return {};
    auto &slot = slots[index];
    if (slot.pending)
        return {};
    if (!slot.image)
        create(slot);
    if (slot.writeInFlight) {
        VkResult state = vkGetFenceStatus(device, slot.written);
        if (state == VK_NOT_READY)
            return {};
        require(state, "poll previous guest window write");
        slot.writeInFlight = false;
    }
    require(vkResetCommandBuffer(slot.command, 0), "reset guest window commands");
    slot.resources = {};
    VkCommandBufferBeginInfo begin{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    begin.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    require(vkBeginCommandBuffer(slot.command, &begin), "begin guest window commands");
    // The presentation reader on the same queue finishes sampling before the next write.
    transition(slot.command, slot.image,
               slot.sequence ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED,
               VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
               slot.sequence ? VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT : VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
               VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, slot.sequence ? VK_ACCESS_SHADER_READ_BIT : 0,
               VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
    if (!encode({device,slot.command,slot.image,slot.view,extent,gpu,bcEnabled,cache,cacheDirty}))
        return {};
    transition(slot.command, slot.image, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
               VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
               VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
    require(vkEndCommandBuffer(slot.command), "finish guest window commands");
    require(vkResetFences(device, 1, &slot.written), "reset guest window fence");
    VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    submit.commandBufferCount = 1;
    submit.pCommandBuffers = &slot.command;
    require(vkQueueSubmit(queue, 1, &submit, slot.written), "submit guest window commands");
    slot.resources = std::move(encode);
    slot.pending = true;
    slot.writeInFlight = true;
    return {window, ++slot.sequence, index};
}

bool GuestWindowImages::owns(Ticket ticket) const {
    return ticket.window == window && ticket.index < slots.size() && ticket.submission &&
           slots[ticket.index].sequence == ticket.submission && slots[ticket.index].pending;
}

VkImageView GuestWindowImages::readyView(VkDevice consumerDevice, VkQueue consumerQueue, Ticket ticket) const {
    if (consumerDevice != device || consumerQueue != queue || !owns(ticket))
        return VK_NULL_HANDLE;
    // The producer submission includes a write-to-fragment-read barrier. A consumer
    // submitted next on this exact queue may sample immediately without a CPU wait.
    return slots[ticket.index].view;
}

void GuestWindowImages::consumed(Ticket ticket) {
    if (owns(ticket))
        slots[ticket.index].pending = false;
}
