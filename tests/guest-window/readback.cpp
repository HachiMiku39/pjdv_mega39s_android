// Pass a private, previously captured RGBA8 game frame. No pixel data is embedded.
#include "../../app/src/main/cpp/GuestWindowImages.h"
#include <algorithm>
#include <array>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <memory>
#include <stdexcept>
#include <vector>

static constexpr size_t bytes = 1280u * 720u * 4u;
static void ok(VkResult r) {
    if (r != VK_SUCCESS)
        throw std::runtime_error("Vulkan result " + std::to_string(r));
}
static void expect(bool result, const char *message) {
    if (!result)
        throw std::runtime_error(message);
}
static std::vector<uint32_t> read(const char *path) {
    size_t n = std::filesystem::file_size(path);
    expect(n % 4 == 0 && n <= bytes, "Unexpected input size");
    std::vector<uint32_t> contents(n / 4);
    std::ifstream file(path, std::ios::binary);
    expect(static_cast<bool>(file.read(reinterpret_cast<char *>(contents.data()), n)), "Cannot read input");
    return contents;
}
static void moveLayout(VkCommandBuffer c, VkImage image, VkImageLayout old, VkImageLayout next,
                       VkAccessFlags before, VkAccessFlags after) {
    VkImageMemoryBarrier b{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    b.image = image;
    b.oldLayout = old;
    b.newLayout = next;
    b.srcAccessMask = before;
    b.dstAccessMask = after;
    b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    vkCmdPipelineBarrier(c, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0, nullptr,
                         0, nullptr, 1, &b);
}

int main(int argc, char **argv) {
    if (argc != 3)
        return 2;
    try {
        const bool clearBlack=std::string(argv[1])=="--apple-f535-clear";
        const bool clearChannels=std::string(argv[1])=="--channel-clear";
        const bool testClear=clearBlack || clearChannels;
        const auto frame = testClear ? std::vector<uint32_t>(bytes/4,clearBlack?0u:0xffff00ffu):read(argv[1]);
        const auto shader=read(argv[2]);
        expect(frame.size() * 4 == bytes && shader.size() >= 5 && shader[0] == 0x07230203,
               "Invalid private input");
        VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
        app.pApplicationName = "PJDV private window QA";
        app.apiVersion = VK_API_VERSION_1_1;
        VkInstanceCreateInfo ic{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
        ic.pApplicationInfo = &app;
        VkInstance instance{};
        ok(vkCreateInstance(&ic, nullptr, &instance));
        uint32_t count = 1;
        VkPhysicalDevice gpu{};
        ok(vkEnumeratePhysicalDevices(instance, &count, nullptr));
        std::vector<VkPhysicalDevice> gpus(count);
        ok(vkEnumeratePhysicalDevices(instance, &count, gpus.data()));
        expect(count > 0, "Missing Vulkan device");
        gpu = gpus.front();
        VkPhysicalDeviceProperties props{};
        vkGetPhysicalDeviceProperties(gpu, &props);
        vkGetPhysicalDeviceQueueFamilyProperties(gpu, &count, nullptr);
        std::vector<VkQueueFamilyProperties> families(count);
        vkGetPhysicalDeviceQueueFamilyProperties(gpu, &count, families.data());
        uint32_t family = 0;
        constexpr auto needed = VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT;
        while (family < count && (families[family].queueFlags & needed) != needed)
            ++family;
        expect(family < count, "Missing graphics + compute queue");
        const float prio = 1;
        VkDeviceQueueCreateInfo qi{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
        qi.queueCount = 1;
        qi.pQueuePriorities = &prio;
        qi.queueFamilyIndex = family;
        VkDeviceCreateInfo dc{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
        dc.queueCreateInfoCount = 1;
        dc.pQueueCreateInfos = &qi;
        VkDevice device{}, other{};
        ok(vkCreateDevice(gpu, &dc, nullptr, &device));
        ok(vkCreateDevice(gpu, &dc, nullptr, &other));
        VkQueue queue{}, otherQueue{};
        vkGetDeviceQueue(device, family, 0, &queue);
        vkGetDeviceQueue(other, family, 0, &otherQueue);
        VkBufferCreateInfo bc{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
        bc.size = 2 * bytes;
        bc.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
        VkBuffer data{};
        ok(vkCreateBuffer(device, &bc, nullptr, &data));
        VkMemoryRequirements mr{};
        vkGetBufferMemoryRequirements(device, data, &mr);
        VkPhysicalDeviceMemoryProperties mp{};
        vkGetPhysicalDeviceMemoryProperties(gpu, &mp);
        uint32_t type = 0;
        constexpr auto host = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
        while (type < mp.memoryTypeCount &&
               (!(mr.memoryTypeBits & (1u << type)) || (mp.memoryTypes[type].propertyFlags & host) != host))
            ++type;
        expect(type < mp.memoryTypeCount, "Missing host buffer");
        VkMemoryAllocateInfo ma{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
        ma.allocationSize = mr.size;
        ma.memoryTypeIndex = type;
        VkDeviceMemory memory{};
        ok(vkAllocateMemory(device, &ma, nullptr, &memory));
        ok(vkBindBufferMemory(device, data, memory, 0));
        void *ptr{};
        ok(vkMapMemory(device, memory, 0, 2 * bytes, 0, &ptr));
        std::memcpy(ptr, frame.data(), bytes);
        std::memset(static_cast<char *>(ptr) + bytes, 0xcd, bytes);
        {
            GuestWindowImages window(gpu, device, queue, family), foreign(gpu, other, otherQueue, family);
            expect(!window.readyView(device, queue, {}), "An empty window presented a frame");
            expect(!window.submit(2, [](const auto &) { return true; }), "Invalid swap index accepted");
            expect(!window.submit(1, [](const auto &) { return false; }), "Cancelled recording published");
            auto owner = std::make_shared<int>(1);
            std::weak_ptr<int> lifetime = owner;
            VkImage source{};
            const auto upload = [&](const GuestWindowImages::Target &t) {
                expect(t.device == device && t.extent.width == 1280 && t.extent.height == 720, "Incorrect target");
                source = t.image;
                moveLayout(t.commands, t.image, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                           VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                           VK_ACCESS_TRANSFER_WRITE_BIT);
                VkBufferImageCopy copy{};
                copy.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
                copy.imageExtent = {1280, 720, 1};
                vkCmdCopyBufferToImage(t.commands, data, t.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &copy);
                moveLayout(t.commands, t.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                           VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, VK_ACCESS_TRANSFER_WRITE_BIT,
                           VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
                return true;
            };
            GuestWindowImages::Encode selected=upload;
            if(testClear) selected=GuestWindowImages::completeClear(clearBlack?std::array<float,4>{0,0,0,0}:std::array<float,4>{1,0,1,1});
            auto ticket = window.submit(1, [selected, &source, keep = owner](const auto &t) { source=t.image;return selected(t); });
            owner.reset();
            expect(!lifetime.expired(), "Producer resources released before completion");
            expect(bool(ticket) && !window.submit(1, upload), "Unconsumed slot overwritten");
            expect(!window.readyView(other, otherQueue, ticket) && !foreign.readyView(other, otherQueue, ticket),
                   "Foreign Vulkan image accepted");
            auto view = window.readyView(device, queue, ticket);
            expect(view && source, "Missing produced image");
            VkDescriptorSetLayoutBinding bindings[]{
                {0, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
                {1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr}};
            VkDescriptorSetLayoutCreateInfo lc{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
            lc.pBindings = bindings;
            lc.bindingCount = 2;
            VkDescriptorSetLayout sl{};
            ok(vkCreateDescriptorSetLayout(device, &lc, nullptr, &sl));
            VkPipelineLayoutCreateInfo pc{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
            pc.setLayoutCount = 1;
            pc.pSetLayouts = &sl;
            VkPipelineLayout pl{};
            ok(vkCreatePipelineLayout(device, &pc, nullptr, &pl));
            VkShaderModuleCreateInfo smc{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
            smc.pCode = shader.data();
            smc.codeSize = shader.size() * 4;
            VkShaderModule sm{};
            ok(vkCreateShaderModule(device, &smc, nullptr, &sm));
            VkComputePipelineCreateInfo cp{VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO};
            cp.layout = pl;
            cp.stage = {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO};
            cp.stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
            cp.stage.module = sm;
            cp.stage.pName = "main";
            VkPipeline pipeline{};
            ok(vkCreateComputePipelines(device, {}, 1, &cp, nullptr, &pipeline));
            VkDescriptorPoolSize sizes[]{{VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1},
                                         {VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1}};
            VkDescriptorPoolCreateInfo dpc{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
            dpc.maxSets = 1;
            dpc.poolSizeCount = 2;
            dpc.pPoolSizes = sizes;
            VkDescriptorPool dp{};
            ok(vkCreateDescriptorPool(device, &dpc, nullptr, &dp));
            VkDescriptorSetAllocateInfo da{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
            da.descriptorPool = dp;
            da.descriptorSetCount = 1;
            da.pSetLayouts = &sl;
            VkDescriptorSet ds{};
            ok(vkAllocateDescriptorSets(device, &da, &ds));
            VkSamplerCreateInfo sc{VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO};
            sc.magFilter = sc.minFilter = VK_FILTER_LINEAR;
            sc.addressModeU = sc.addressModeV = sc.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
            VkSampler sampler{};
            ok(vkCreateSampler(device, &sc, nullptr, &sampler));
            VkDescriptorImageInfo sampled{sampler, view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
            VkDescriptorBufferInfo out{data, bytes, bytes};
            VkWriteDescriptorSet writes[2]{};
            for (unsigned i = 0; i < 2; ++i) {
                writes[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
                writes[i].dstSet = ds;
                writes[i].dstBinding = i;
                writes[i].descriptorCount = 1;
                writes[i].descriptorType = bindings[i].descriptorType;
            }
            writes[0].pImageInfo = &sampled;
            writes[1].pBufferInfo = &out;
            vkUpdateDescriptorSets(device, 2, writes, 0, nullptr);
            VkCommandPoolCreateInfo poolInfo{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
            poolInfo.queueFamilyIndex = family;
            VkCommandPool pool{};
            ok(vkCreateCommandPool(device, &poolInfo, nullptr, &pool));
            VkCommandBufferAllocateInfo ac{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
            ac.commandPool = pool;
            ac.commandBufferCount = 1;
            VkCommandBuffer cmd{};
            ok(vkAllocateCommandBuffers(device, &ac, &cmd));
            VkCommandBufferBeginInfo begin{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
            ok(vkBeginCommandBuffer(cmd, &begin));
            // Test uses compute to read texels; real composition uses the fragment stage.
            moveLayout(cmd, source, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                       VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_ACCESS_MEMORY_WRITE_BIT,
                       VK_ACCESS_SHADER_READ_BIT);
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pl, 0, 1, &ds, 0, nullptr);
            vkCmdDispatch(cmd, 160, 90, 1);
            VkMemoryBarrier hostRead{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
            hostRead.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
            hostRead.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, 1,
                                 &hostRead, 0, nullptr, 0, nullptr);
            ok(vkEndCommandBuffer(cmd));
            VkSubmitInfo submission{VK_STRUCTURE_TYPE_SUBMIT_INFO};
            submission.commandBufferCount = 1;
            submission.pCommandBuffers = &cmd;
            ok(vkQueueSubmit(queue, 1, &submission, {}));
            window.consumed(ticket);
            expect(!window.readyView(device, queue, ticket), "Repeat present accepted");
            ok(vkQueueWaitIdle(queue));
            const auto *readback = reinterpret_cast<const uint32_t *>(static_cast<const char *>(ptr) + bytes);
            expect(std::equal(frame.begin(), frame.end(), readback), "Color readback differs");
            auto second = window.submit(1, upload);
            expect(lifetime.expired(), "Completed producer resources retained");
            expect(second.submission != ticket.submission && !window.readyView(device, queue, ticket),
                   "Stale ticket accepted");
            ok(vkQueueWaitIdle(queue));
            vkDestroyCommandPool(device, pool, nullptr);
            vkDestroyDescriptorPool(device, dp, nullptr);
            vkDestroySampler(device, sampler, nullptr);
            vkDestroyPipeline(device, pipeline, nullptr);
            vkDestroyShaderModule(device, sm, nullptr);
            vkDestroyPipelineLayout(device, pl, nullptr);
            vkDestroyDescriptorSetLayout(device, sl, nullptr);
        }
        vkUnmapMemory(device, memory);
        vkDestroyBuffer(device, data, nullptr);
        vkFreeMemory(device, memory, nullptr);
        vkDestroyDevice(other, nullptr);
        vkDestroyDevice(device, nullptr);
        vkDestroyInstance(instance, nullptr);
        std::printf("gpu=%s performed=%s RGBA8=1280x720 matchedPixels=921600 mismatches=0 foreignDeviceRejected=1 "
                    "emptyRejected=1 staleRejected=1 guestGameFrames=0\n",
                    props.deviceName,testClear?"clear":"upload");
    } catch (const std::exception &e) {
        std::fprintf(stderr, "%s\n", e.what());
        return 1;
    }
}
