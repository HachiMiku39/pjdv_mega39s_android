// Two triangles exercise real vertex attributes, both per-stage constant buffers,
// the support buffer, the fragment texture and host-visible color readback.
class Draw {
    struct Image {
        VkImage handle{};
        VkImageView view{};
        VkDeviceMemory memory{};
    };
    VkDevice device;
    VkPhysicalDeviceMemoryProperties memory{};
    Image target{}, texture{};
    VkBuffer buffer{};
    VkDeviceMemory hostMemory{};
    uint8_t* mapped{};
    VkFramebuffer framebuffer{};
    VkCommandPool commands{};
    VkDescriptorPool descriptors{};
    VkSampler sampler{};
    VkFence finished{};
    VkQueue queue{};
    static constexpr VkDeviceSize matrix = 65536, mode = 131072, vertices = 196608;
    static constexpr VkDeviceSize upload = 197120, readback = 197632;

    uint32_t type(uint32_t allowed, VkMemoryPropertyFlags required) const {
        for (uint32_t i = 0; i < memory.memoryTypeCount; ++i)
            if ((allowed & (1u << i)) && (memory.memoryTypes[i].propertyFlags & required) == required)
                return i;
        throw std::runtime_error("No compatible memory type");
    }

    VkDeviceMemory allocate(const VkMemoryRequirements& req, VkMemoryPropertyFlags flags) {
        VkMemoryAllocateInfo ai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
        ai.allocationSize = req.size;
        ai.memoryTypeIndex = type(req.memoryTypeBits, flags);
        VkDeviceMemory mem{};
        check(vkAllocateMemory(device, &ai, nullptr, &mem), "vkAllocateMemory");
        return mem;
    }

    void makeImage(Image& image, unsigned pixels, VkImageUsageFlags usage) {
        VkImageCreateInfo ci{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
        ci.imageType = VK_IMAGE_TYPE_2D;
        ci.format = VK_FORMAT_R8G8B8A8_UNORM;
        ci.extent = {pixels, pixels, 1};
        ci.mipLevels = ci.arrayLayers = 1;
        ci.samples = VK_SAMPLE_COUNT_1_BIT;
        ci.tiling = VK_IMAGE_TILING_OPTIMAL;
        ci.usage = usage;
        check(vkCreateImage(device, &ci, nullptr, &image.handle), "vkCreateImage");
        VkMemoryRequirements req{};
        vkGetImageMemoryRequirements(device, image.handle, &req);
        image.memory = allocate(req, 0);
        check(vkBindImageMemory(device, image.handle, image.memory, 0), "vkBindImageMemory");
        VkImageViewCreateInfo vi{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
        vi.image = image.handle;
        vi.viewType = VK_IMAGE_VIEW_TYPE_2D;
        vi.format = ci.format;
        vi.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        check(vkCreateImageView(device, &vi, nullptr, &image.view), "vkCreateImageView");
    }

    void makeBuffer() {
        VkBufferCreateInfo ci{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
        ci.size = readback + edge * edge * 4;
        ci.usage = VK_BUFFER_USAGE_VERTEX_BUFFER_BIT | VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT |
                VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
        check(vkCreateBuffer(device, &ci, nullptr, &buffer), "vkCreateBuffer");
        VkMemoryRequirements req{};
        vkGetBufferMemoryRequirements(device, buffer, &req);
        hostMemory = allocate(req, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        check(vkBindBufferMemory(device, buffer, hostMemory, 0), "vkBindBufferMemory");
        void* data{};
        check(vkMapMemory(device, hostMemory, 0, ci.size, 0, &data), "vkMapMemory");
        mapped = static_cast<uint8_t*>(data);
        std::memset(mapped, 0, ci.size);
        auto uniform = [this](size_t offset, float value) { std::memcpy(mapped + offset, &value, 4); };
        for (int i = 0; i < 4; ++i) uniform(matrix + (i * 4 + i) * 4, 1);
        uniform(mode, 2);       // Sprite overlay blend mode takes texel coordinates from FragCoord.
        uniform(192, edge / 2); // Divide screen coordinates to address each quadrant.
        uniform(208, 1);        // Unmodified source texel coordinates.
        struct Vertex { float position[4]; uint32_t colorBits[4]; };
        static_assert(sizeof(Vertex) == 32);
        constexpr float corners[][2]{{-.75f,-.75f},{.75f,-.75f},{-.75f,.75f},
                                      {-.75f,.75f},{.75f,-.75f},{.75f,.75f}};
        for (int i = 0; i < 6; ++i) {
            Vertex vertex{{corners[i][0],corners[i][1],.5f,1},{128,128,128,255}};
            std::memcpy(mapped + vertices + i * sizeof(Vertex), &vertex, sizeof(vertex));
        }
        const uint8_t pixels[]{255,0,0,255, 0,255,0,255, 0,0,255,255, 128,128,128,255};
        std::memcpy(mapped + upload, pixels, sizeof(pixels));
    }

    void imageBarrier(VkCommandBuffer cmd, VkImage image, VkImageLayout from, VkImageLayout to,
                      VkPipelineStageFlags src, VkPipelineStageFlags dst,
                      VkAccessFlags before, VkAccessFlags after) {
        VkImageMemoryBarrier barrier{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
        barrier.oldLayout = from;
        barrier.newLayout = to;
        barrier.srcAccessMask = before;
        barrier.dstAccessMask = after;
        barrier.srcQueueFamilyIndex = barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        barrier.image = image;
        barrier.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        vkCmdPipelineBarrier(cmd, src, dst, 0, 0, nullptr, 0, nullptr, 1, &barrier);
    }

    void setResources(VkDescriptorSetLayout vs, VkDescriptorSetLayout ps, VkDescriptorSet* sets) {
        VkSamplerCreateInfo sc{VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO};
        sc.magFilter = sc.minFilter = VK_FILTER_NEAREST;
        sc.addressModeU = sc.addressModeV = sc.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        check(vkCreateSampler(device, &sc, nullptr, &sampler), "vkCreateSampler");
        VkDescriptorPoolSize sizes[]{{VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 4},
                                     {VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1}};
        VkDescriptorPoolCreateInfo pc{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
        pc.maxSets = 2;
        pc.poolSizeCount = 2;
        pc.pPoolSizes = sizes;
        check(vkCreateDescriptorPool(device, &pc, nullptr, &descriptors), "vkCreateDescriptorPool");
        VkDescriptorSetLayout layouts[]{vs, ps};
        VkDescriptorSetAllocateInfo ac{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
        ac.descriptorPool = descriptors;
        ac.descriptorSetCount = 2;
        ac.pSetLayouts = layouts;
        check(vkAllocateDescriptorSets(device, &ac, sets), "vkAllocateDescriptorSets");

        VkDescriptorBufferInfo buffers[]{{buffer, 0, 1392}, {buffer, matrix, 65536}, {buffer, mode, 65536}};
        VkDescriptorImageInfo image{sampler, texture.view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
        VkWriteDescriptorSet writes[5]{};
        VkDescriptorSet targetSets[]{sets[0], sets[0], sets[1], sets[1], sets[1]};
        uint32_t slots[]{0,1,0,1,2};
        int bufferIndices[]{0,1,0,-1,2};
        for (int i = 0; i < 5; ++i) {
            writes[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
            writes[i].dstSet = targetSets[i];
            writes[i].dstBinding = slots[i];
            writes[i].descriptorCount = 1;
            if (bufferIndices[i] < 0) {
                writes[i].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
                writes[i].pImageInfo = &image;
            } else {
                writes[i].descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
                writes[i].pBufferInfo = &buffers[bufferIndices[i]];
            }
        }
        vkUpdateDescriptorSets(device, 5, writes, 0, nullptr);
    }

public:
    static constexpr unsigned edge = 64;
    Draw(VkPhysicalDevice gpu, VkDevice d) : device(d) { vkGetPhysicalDeviceMemoryProperties(gpu, &memory); }
    ~Draw() {
        if (queue) vkQueueWaitIdle(queue);
        if (finished) vkDestroyFence(device, finished, nullptr);
        if (commands) vkDestroyCommandPool(device, commands, nullptr);
        if (framebuffer) vkDestroyFramebuffer(device, framebuffer, nullptr);
        if (descriptors) vkDestroyDescriptorPool(device, descriptors, nullptr);
        if (sampler) vkDestroySampler(device, sampler, nullptr);
        for (const Image* i : {&target, &texture}) {
            if (i->view) vkDestroyImageView(device, i->view, nullptr);
            if (i->handle) vkDestroyImage(device, i->handle, nullptr);
            if (i->memory) vkFreeMemory(device, i->memory, nullptr);
        }
        if (mapped) vkUnmapMemory(device, hostMemory);
        if (buffer) vkDestroyBuffer(device, buffer, nullptr);
        if (hostMemory) vkFreeMemory(device, hostMemory, nullptr);
    }

    void run(uint32_t family, VkRenderPass pass, VkPipeline pipeline,
             VkPipelineLayout layout, VkDescriptorSetLayout vs, VkDescriptorSetLayout ps) {
        makeBuffer();
        makeImage(target, edge, VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT);
        makeImage(texture, 2, VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
        VkDescriptorSet sets[2]{};
        setResources(vs, ps, sets);
        VkFramebufferCreateInfo fb{VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO};
        fb.renderPass = pass;
        fb.attachmentCount = 1;
        fb.pAttachments = &target.view;
        fb.width = fb.height = edge;
        fb.layers = 1;
        check(vkCreateFramebuffer(device, &fb, nullptr, &framebuffer), "vkCreateFramebuffer");
        VkCommandPoolCreateInfo pc{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
        pc.queueFamilyIndex = family;
        check(vkCreateCommandPool(device, &pc, nullptr, &commands), "vkCreateCommandPool");
        VkCommandBufferAllocateInfo ac{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
        ac.commandPool = commands;
        ac.commandBufferCount = 1;
        ac.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        VkCommandBuffer cmd{};
        check(vkAllocateCommandBuffers(device, &ac, &cmd), "vkAllocateCommandBuffers");
        VkCommandBufferBeginInfo begin{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
        check(vkBeginCommandBuffer(cmd, &begin), "vkBeginCommandBuffer");
        imageBarrier(cmd, texture.handle, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                     VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, VK_ACCESS_TRANSFER_WRITE_BIT);
        VkBufferImageCopy copy{};
        copy.bufferOffset = upload;
        copy.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT,0,0,1};
        copy.imageExtent = {2,2,1};
        vkCmdCopyBufferToImage(cmd, buffer, texture.handle, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &copy);
        imageBarrier(cmd, texture.handle, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                     VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                     VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
        VkClearValue black{};
        black.color.float32[3] = 1;
        VkRenderPassBeginInfo rc{VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO};
        rc.renderPass = pass;
        rc.framebuffer = framebuffer;
        rc.renderArea.extent = {edge,edge};
        rc.clearValueCount = 1;
        rc.pClearValues = &black;
        vkCmdBeginRenderPass(cmd, &rc, VK_SUBPASS_CONTENTS_INLINE);
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, layout, 0, 2, sets, 0, nullptr);
        vkCmdBindVertexBuffers(cmd, 0, 1, &buffer, &vertices);
        vkCmdDraw(cmd, 6, 1, 0, 0);
        vkCmdEndRenderPass(cmd);
        imageBarrier(cmd, target.handle, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                     VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                     VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
        copy.bufferOffset = readback;
        copy.imageExtent = {edge,edge,1};
        vkCmdCopyImageToBuffer(cmd, target.handle, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, buffer, 1, &copy);
        VkBufferMemoryBarrier host{VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER};
        host.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
        host.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
        host.srcQueueFamilyIndex = host.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        host.buffer = buffer;
        host.offset = readback;
        host.size = edge * edge * 4;
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                             0, 0, nullptr, 1, &host, 0, nullptr);
        check(vkEndCommandBuffer(cmd), "vkEndCommandBuffer");
        VkFenceCreateInfo fc{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
        check(vkCreateFence(device, &fc, nullptr, &finished), "vkCreateFence");
        VkSubmitInfo sub{VK_STRUCTURE_TYPE_SUBMIT_INFO};
        sub.commandBufferCount = 1;
        sub.pCommandBuffers = &cmd;
        vkGetDeviceQueue(device, family, 0, &queue);
        check(vkQueueSubmit(queue, 1, &sub, finished), "vkQueueSubmit");
        check(vkWaitForFences(device, 1, &finished, VK_TRUE, 5000000000ULL), "vkWaitForFences");

        uint32_t changed = 0, errors = 0;
        for (unsigned y = 0; y < edge; ++y) {
            for (unsigned x = 0; x < edge; ++x) {
                const uint8_t* p = mapped + readback + 4 * (y * edge + x);
                if (p[0] || p[1] || p[2]) changed++;
                const bool inside = x >= 8 && x < 56 && y >= 8 && y < 56;
                unsigned quadrant = (x >= 32) + 2 * (y >= 32);
                const int colors[][3]{{255,0,0}, {0,255,0}, {0,0,255}, {128,128,128}};
                for (int c = 0; c < 3; ++c)
                    if (std::abs(int(p[c]) - (inside ? colors[quadrant][c] : 0)) > 2) { errors++; break; }
                if (p[3] != 255) errors++;
                if ((x==16 || x==48) && (y==16 || y==48))
                    std::printf("sample[%u,%u]=%u,%u,%u,%u\n",x,y,p[0],p[1],p[2],p[3]);
            }
        }
        std::printf("drawCalls=1 target=64x64 nonclearPixels=%u expectedNonclear=2304 mismatches=%u\n",changed,errors);
        if (changed != 2304 || errors) throw std::runtime_error("Diagnostic quad readback differs");
    }
};
