#include "GuestSpriteGpuDraw.h"
#include "GuestSpriteShaders.h"
#include <cmath>
#include <memory>
extern "C" {
#include "nvn_texture/tex/nvn_deswizzle.h"
}
namespace pjdv {
namespace {
using Sample = GuestSpriteGeometry::Sample;
using Target = GuestWindowImages::Target;
void checked(VkResult r, const char *op) {
    if (r != VK_SUCCESS)
        throw GuestWindowError(r, op);
}
size_t aligned(size_t n, size_t a) { return (n + a - 1) / a * a; }
struct DrawObjects {
    VkDevice dev{};
    VkBuffer buffer{};
    VkDeviceMemory bufMem{}, texMem{};
    VkImage tex{};
    VkImageView view{};
    VkSampler sampler{};
    VkDescriptorSetLayout sets[2]{};
    VkDescriptorPool pool{};
    VkPipelineLayout pl{};
    VkRenderPass pass{};
    VkFramebuffer fb{};
    VkShaderModule modules[2]{};
    VkPipeline pipe{};
    ~DrawObjects() {
        if (!dev)
            return;
        vkDestroyPipeline(dev, pipe, nullptr);
        vkDestroyFramebuffer(dev, fb, nullptr);
        vkDestroyRenderPass(dev, pass, nullptr);
        vkDestroyPipelineLayout(dev, pl, nullptr);
        vkDestroyDescriptorPool(dev, pool, nullptr);
        for (auto s : sets)
            vkDestroyDescriptorSetLayout(dev, s, nullptr);
        for (auto m : modules)
            vkDestroyShaderModule(dev, m, nullptr);
        vkDestroySampler(dev, sampler, nullptr);
        vkDestroyImageView(dev, view, nullptr);
        vkDestroyImage(dev, tex, nullptr);
        vkFreeMemory(dev, texMem, nullptr);
        vkDestroyBuffer(dev, buffer, nullptr);
        vkFreeMemory(dev, bufMem, nullptr);
    }
    void allocate(VkPhysicalDevice gpu, VkMemoryRequirements req, VkMemoryPropertyFlags flags,
                  VkDeviceMemory &result) {
        VkPhysicalDeviceMemoryProperties props{};
        vkGetPhysicalDeviceMemoryProperties(gpu, &props);
        for (uint32_t i = 0; i < props.memoryTypeCount; ++i) {
            if (!(req.memoryTypeBits & (1u << i)) || (props.memoryTypes[i].propertyFlags & flags) != flags)
                continue;
            VkMemoryAllocateInfo a{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
            a.allocationSize = req.size;
            a.memoryTypeIndex = i;
            checked(vkAllocateMemory(dev, &a, nullptr, &result), "allocate sprite memory");
            return;
        }
        throw GuestWindowError(VK_ERROR_FEATURE_NOT_PRESENT, "sprite memory type");
    }
};
std::optional<VkSamplerAddressMode> wrap(uint32_t w) {
    switch (w) {
    case 1:
        return VK_SAMPLER_ADDRESS_MODE_REPEAT;
    case 6:
        return VK_SAMPLER_ADDRESS_MODE_MIRRORED_REPEAT;
    case 7:
        return VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    default:
        return {};
    }
}
struct Data {
    std::shared_ptr<const Sample> draw;
    std::shared_ptr<const SpriteShaders> shaders;
    std::vector<uint8_t> blocks;
    std::vector<VkBufferImageCopy> regions;
    VkComponentMapping swizzle{};
    VkSamplerCreateInfo sampler{VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO};
    uint32_t firstLevel{}, levelCount{};
    bool prepare() {
        if (draw->kind != 0 || draw->stride != 24 || (draw->primitive != 4 && draw->primitive != 5) ||
            !draw->colorTarget || !draw->textures[0] || draw->vertexConstants.size() != 64 ||
            draw->vertices.empty() || draw->vertices.size() % 24 || draw->indices.empty() || !shaders ||
            shaders->vertex.empty() || shaders->fragment.empty() || shaders->fragmentConstants.size() != 256)
            return false;
        for (auto index : draw->indices)
            if (int64_t(index) + draw->base < 0 ||
                uint64_t(int64_t(index) + draw->base) >= draw->vertices.size() / 24)
                return false;
        const auto &t = *draw->textures[0];
        const auto &s = t.binding.desc;
        const auto &v = t.binding.view;
        if (!s.packaged || t.storage.size() != s.storageSize || s.target != 1 || s.format != 0x4b ||
            s.depth != 1 || !s.width || s.width > 2048 || !s.height || s.height > 1024 || s.levels < 2 ||
            s.levels > 12 || s.layout[0] > 5 || (s.flags & 0x10) || s.samples > 1 || !t.binding.sampling ||
            (v.target != -1 && v.target != 1) || (v.format != -1 && v.format != 0x4b) || v.layer != 0 ||
            (v.layers != -1 && v.layers != 1) || v.level < 0 || uint32_t(v.level) >= s.levels)
            return false;
        firstLevel = uint32_t(v.level);
        levelCount = v.levels == -1 ? s.levels - firstLevel : uint32_t(v.levels);
        if (!levelCount || levelCount > s.levels - firstLevel)
            return false;
        VkComponentSwizzle sw[4];
        const VkComponentSwizzle choices[]{VK_COMPONENT_SWIZZLE_ZERO, VK_COMPONENT_SWIZZLE_ONE,
                                           VK_COMPONENT_SWIZZLE_R,    VK_COMPONENT_SWIZZLE_G,
                                           VK_COMPONENT_SWIZZLE_B,    VK_COMPONENT_SWIZZLE_A};
        for (unsigned i = 0; i < 4; ++i) {
            auto c = v.swizzle[i];
            if (c < -1 || c > 5)
                return false;
            sw[i] = c == -1 ? VK_COMPONENT_SWIZZLE_IDENTITY : choices[c];
        }
        swizzle = {sw[0], sw[1], sw[2], sw[3]};
        const auto &p = *t.binding.sampling;
        auto u = wrap(p.wrapS), w = wrap(p.wrapT);
        if (!u || !w || p.compare || p.reduction || p.anisotropy != 1 || p.magFilter > 1 || p.minFilter > 5 ||
            !std::isfinite(p.lodMin) || !std::isfinite(p.lodMax) || p.lodMax < p.lodMin ||
            !std::isfinite(p.bias) || p.bias != 0.f)
            return false;
        sampler.magFilter = p.magFilter ? VK_FILTER_LINEAR : VK_FILTER_NEAREST;
        sampler.minFilter = p.minFilter % 2 ? VK_FILTER_LINEAR : VK_FILTER_NEAREST;
        sampler.mipmapMode = p.minFilter >= 4 ? VK_SAMPLER_MIPMAP_MODE_LINEAR : VK_SAMPLER_MIPMAP_MODE_NEAREST;
        sampler.minLod = std::clamp(p.lodMin, 0.f, float(levelCount - 1));
        sampler.maxLod = p.minFilter < 2 ? 0.f : std::clamp(p.lodMax, 0.f, float(levelCount - 1));
        if (sampler.minLod > sampler.maxLod)
            return false;
        sampler.addressModeU = *u;
        sampler.addressModeV = *w;
        sampler.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        nvn_texdesc d{int(s.target), int(s.format), int(s.flags), int(s.samples), s.width,
                      s.height,      s.depth,       s.levels,     s.stride,       int(s.layout[0]) + 1};
        nvn_texlayout layout{};
        nvn_tex_layout(&d, &layout);
        if (!layout.size || layout.size > t.storage.size() || layout.layers != 1)
            return false;
        for (unsigned i = 0; i < s.levels; i++) {
            uint32_t row, rows, z, bpb;
            uint64_t base;
            unsigned th, td;
            if (nvn_deswizzle_geom(&d, i, 0, &row, &rows, &z, &base, &th, &td, &bpb) || z != 1 || bpb != 16 ||
                !row || !rows)
                return false;
            size_t offset = blocks.size();
            const size_t len = size_t(row) * rows;
            if (len > 4u * 1024 * 1024 - offset)
                return false;
            blocks.resize(offset + len);
            if (nvn_deswizzle(&d, i, 0, t.storage.data(), blocks.data() + offset, row))
                return false;
            VkBufferImageCopy region{};
            region.bufferOffset = offset;
            region.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, i, 0, 1};
            region.imageExtent = {std::max(1u, s.width >> i), std::max(1u, s.height >> i), 1};
            regions.push_back(region);
        }
        return true;
    }
};
void imageBarrier(VkCommandBuffer cb, VkImage img, uint32_t mips, VkImageLayout before, VkImageLayout after,
                  VkPipelineStageFlags src, VkPipelineStageFlags dst, VkAccessFlags srcAccess,
                  VkAccessFlags dstAccess) {
    VkImageMemoryBarrier b{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    b.image = img;
    b.oldLayout = before;
    b.newLayout = after;
    b.srcAccessMask = srcAccess;
    b.dstAccessMask = dstAccess;
    b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, mips, 0, 1};
    vkCmdPipelineBarrier(cb, src, dst, 0, 0, nullptr, 0, nullptr, 1, &b);
}
bool encode(const Target &t, Data &p, DrawObjects &o) {
    if (!t.gpu || !t.device || !t.view || t.extent.width != 1280 || t.extent.height != 720)
        return false;
    const auto &d = *p.draw;
    const auto &img = d.textures[0]->binding.desc;
    VkPhysicalDeviceFeatures features{};
    vkGetPhysicalDeviceFeatures(t.gpu, &features);
    VkFormatProperties fmt{};
    vkGetPhysicalDeviceFormatProperties(t.gpu, VK_FORMAT_BC5_UNORM_BLOCK, &fmt);
    const auto need = VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT |
                      VK_FORMAT_FEATURE_TRANSFER_DST_BIT;
    if (!t.bcEnabled || !features.textureCompressionBC || (fmt.optimalTilingFeatures & need) != need)
        return false;
    o.dev = t.device;
    VkPhysicalDeviceProperties props{};
    vkGetPhysicalDeviceProperties(t.gpu, &props);
    const size_t ua = std::max<VkDeviceSize>(16, props.limits.minUniformBufferOffsetAlignment);
    size_t indices = aligned(d.vertices.size(), 4), vs = aligned(indices + d.indices.size() * 2, ua);
    size_t fs = aligned(vs + 64, ua), atlas = aligned(fs + 256, 16), total = atlas + p.blocks.size();
    VkBufferCreateInfo buf{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
    buf.size = total;
    buf.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT |
                VK_BUFFER_USAGE_VERTEX_BUFFER_BIT | VK_BUFFER_USAGE_INDEX_BUFFER_BIT;
    checked(vkCreateBuffer(o.dev, &buf, nullptr, &o.buffer), "sprite buffer");
    VkMemoryRequirements mr{};
    vkGetBufferMemoryRequirements(o.dev, o.buffer, &mr);
    o.allocate(t.gpu, mr, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, o.bufMem);
    checked(vkBindBufferMemory(o.dev, o.buffer, o.bufMem, 0), "bind sprite buffer");
    void *mapping{};
    checked(vkMapMemory(o.dev, o.bufMem, 0, total, 0, &mapping), "map sprite input");
    auto *mem = static_cast<uint8_t *>(mapping);
    std::memcpy(mem, d.vertices.data(), d.vertices.size());
    std::memcpy(mem + indices, d.indices.data(), d.indices.size() * 2);
    std::memcpy(mem + vs, d.vertexConstants.data(), 64);
    std::memcpy(mem + fs, p.shaders->fragmentConstants.data(), 256);
    std::memcpy(mem + atlas, p.blocks.data(), p.blocks.size());
    vkUnmapMemory(o.dev, o.bufMem);
    VkImageCreateInfo ci{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    ci.imageType = VK_IMAGE_TYPE_2D;
    ci.format = VK_FORMAT_BC5_UNORM_BLOCK;
    ci.extent = {img.width, img.height, 1};
    ci.mipLevels = img.levels;
    ci.arrayLayers = 1;
    ci.samples = VK_SAMPLE_COUNT_1_BIT;
    ci.tiling = VK_IMAGE_TILING_OPTIMAL;
    ci.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    checked(vkCreateImage(o.dev, &ci, nullptr, &o.tex), "sprite atlas");
    vkGetImageMemoryRequirements(o.dev, o.tex, &mr);
    o.allocate(t.gpu, mr, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, o.texMem);
    checked(vkBindImageMemory(o.dev, o.tex, o.texMem, 0), "bind sprite atlas");
    VkImageViewCreateInfo vi{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
    vi.image = o.tex;
    vi.viewType = VK_IMAGE_VIEW_TYPE_2D;
    vi.format = ci.format;
    vi.components = p.swizzle;
    vi.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, p.firstLevel, p.levelCount, 0, 1};
    checked(vkCreateImageView(o.dev, &vi, nullptr, &o.view), "sprite texture view");
    checked(vkCreateSampler(o.dev, &p.sampler, nullptr, &o.sampler), "sprite sampler");
    for (unsigned i = 0; i < 2; i++) {
        VkDescriptorSetLayoutBinding b[3]{};
        for (unsigned j = 0; j < (i ? 3u : 2u); j++) {
            b[j].binding = j;
            b[j].descriptorCount = 1;
            b[j].descriptorType =
                i && j == 1 ? VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER : VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
            b[j].stageFlags = i ? VK_SHADER_STAGE_FRAGMENT_BIT : VK_SHADER_STAGE_VERTEX_BIT;
        }
        VkDescriptorSetLayoutCreateInfo c{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
        c.bindingCount = i ? 3 : 2;
        c.pBindings = b;
        checked(vkCreateDescriptorSetLayout(o.dev, &c, nullptr, &o.sets[i]), "sprite descriptor layout");
    }
    VkDescriptorPoolSize sz[] = {{VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 4},
                                 {VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1}};
    VkDescriptorPoolCreateInfo pool{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
    pool.maxSets = 2;
    pool.poolSizeCount = 2;
    pool.pPoolSizes = sz;
    checked(vkCreateDescriptorPool(o.dev, &pool, nullptr, &o.pool), "sprite descriptor pool");
    VkDescriptorSet sets[2]{};
    VkDescriptorSetAllocateInfo ai{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
    ai.descriptorPool = o.pool;
    ai.descriptorSetCount = 2;
    ai.pSetLayouts = o.sets;
    checked(vkAllocateDescriptorSets(o.dev, &ai, sets), "allocate sprite descriptors");
    VkDescriptorBufferInfo transform{o.buffer, vs, 64}, constant{o.buffer, fs, 256};
    VkDescriptorImageInfo tex{o.sampler, o.view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
    // Both programs preserve descriptor 0 in reflection but the optimized stages do not access it.
    for (unsigned i = 0; i < 2; i++)
        for (unsigned j = 0; j < (i ? 3u : 2u); j++) {
            VkWriteDescriptorSet w{VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET};
            w.dstSet = sets[i];
            w.dstBinding = j;
            w.descriptorCount = 1;
            if (i && j == 1) {
                w.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
                w.pImageInfo = &tex;
            } else {
                w.descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
                w.pBufferInfo = i ? &constant : &transform;
            }
            vkUpdateDescriptorSets(o.dev, 1, &w, 0, nullptr);
        }
    VkPipelineLayoutCreateInfo layout{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
    layout.setLayoutCount = 2;
    layout.pSetLayouts = o.sets;
    checked(vkCreatePipelineLayout(o.dev, &layout, nullptr, &o.pl), "sprite pipeline layout");
    VkAttachmentDescription att{};
    att.format = VK_FORMAT_R8G8B8A8_UNORM;
    att.samples = VK_SAMPLE_COUNT_1_BIT;
    att.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
    att.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
    att.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
    att.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
    att.initialLayout = att.finalLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
    VkAttachmentReference ref{0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL};
    VkSubpassDescription sub{};
    sub.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
    sub.colorAttachmentCount = 1;
    sub.pColorAttachments = &ref;
    VkRenderPassCreateInfo pass{VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO};
    pass.attachmentCount = pass.subpassCount = 1;
    pass.pAttachments = &att;
    pass.pSubpasses = &sub;
    checked(vkCreateRenderPass(o.dev, &pass, nullptr, &o.pass), "sprite isolation pass");
    VkFramebufferCreateInfo fc{VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO};
    fc.renderPass = o.pass;
    fc.attachmentCount = 1;
    fc.pAttachments = &t.view;
    fc.width = t.extent.width;
    fc.height = t.extent.height;
    fc.layers = 1;
    checked(vkCreateFramebuffer(o.dev, &fc, nullptr, &o.fb), "sprite framebuffer");
    VkPipelineShaderStageCreateInfo stages[2]{};
    for (unsigned i = 0; i < 2; i++) {
        const auto &code = i ? p.shaders->fragment : p.shaders->vertex;
        VkShaderModuleCreateInfo m{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
        m.codeSize = code.size() * 4;
        m.pCode = code.data();
        checked(vkCreateShaderModule(o.dev, &m, nullptr, &o.modules[i]), "sprite shader module");
        stages[i].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        stages[i].stage = i ? VK_SHADER_STAGE_FRAGMENT_BIT : VK_SHADER_STAGE_VERTEX_BIT;
        stages[i].module = o.modules[i];
        stages[i].pName = "main";
    }
    VkVertexInputBindingDescription vb{0, 24, VK_VERTEX_INPUT_RATE_VERTEX};
    VkVertexInputAttributeDescription attrs[] = {{0, 0, VK_FORMAT_R32G32B32_SFLOAT, 0},
                                                 {1, 0, VK_FORMAT_R8G8B8A8_UINT, 12},
                                                 {2, 0, VK_FORMAT_R32G32_SFLOAT, 16}};
    VkPipelineVertexInputStateCreateInfo input{VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO};
    input.vertexBindingDescriptionCount = 1;
    input.pVertexBindingDescriptions = &vb;
    input.vertexAttributeDescriptionCount = 3;
    input.pVertexAttributeDescriptions = attrs;
    VkPipelineInputAssemblyStateCreateInfo assembly{
        VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO};
    assembly.topology =
        d.primitive == 4 ? VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST : VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP;
    VkViewport vp{0, 0, 1280, 720, 0, 1};
    VkRect2D sc{{0, 0}, t.extent};
    VkPipelineViewportStateCreateInfo viewport{VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO};
    viewport.viewportCount = viewport.scissorCount = 1;
    viewport.pViewports = &vp;
    viewport.pScissors = &sc;
    VkPipelineRasterizationStateCreateInfo raster{VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO};
    raster.lineWidth = 1;
    raster.polygonMode = VK_POLYGON_MODE_FILL;
    VkPipelineMultisampleStateCreateInfo ms{VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO};
    ms.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;
    // Isolate raw material output. Gameplay blending depends on earlier surface contents.
    VkPipelineColorBlendAttachmentState dst{};
    dst.colorWriteMask = 15;
    VkPipelineColorBlendStateCreateInfo bl{VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO};
    bl.attachmentCount = 1;
    bl.pAttachments = &dst;
    VkGraphicsPipelineCreateInfo pipe{VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO};
    pipe.stageCount = 2;
    pipe.pStages = stages;
    pipe.pVertexInputState = &input;
    pipe.pInputAssemblyState = &assembly;
    pipe.pViewportState = &viewport;
    pipe.pRasterizationState = &raster;
    pipe.pMultisampleState = &ms;
    pipe.pColorBlendState = &bl;
    pipe.layout = o.pl;
    pipe.renderPass = o.pass;
    checked(t.createGraphicsPipeline(pipe,&o.pipe),
            "sprite graphics pipeline");
    auto cmd = t.commands;
    imageBarrier(cmd, o.tex, img.levels, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                 VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                 VK_ACCESS_TRANSFER_WRITE_BIT);
    auto copies = p.regions;
    for (auto &region : copies)
        region.bufferOffset += atlas;
    vkCmdCopyBufferToImage(cmd, o.buffer, o.tex, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copies.size(),
                           copies.data());
    imageBarrier(cmd, o.tex, img.levels, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                 VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_PIPELINE_STAGE_TRANSFER_BIT,
                 VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                 VK_ACCESS_SHADER_READ_BIT);
    VkClearValue clear{};
    VkRenderPassBeginInfo begin{VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO};
    begin.renderPass = o.pass;
    begin.framebuffer = o.fb;
    begin.renderArea = sc;
    begin.clearValueCount = 1;
    begin.pClearValues = &clear;
    vkCmdBeginRenderPass(cmd, &begin, VK_SUBPASS_CONTENTS_INLINE);
    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, o.pipe);
    vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, o.pl, 0, 2, sets, 0, nullptr);
    VkDeviceSize zero = 0;
    vkCmdBindVertexBuffers(cmd, 0, 1, &o.buffer, &zero);
    vkCmdBindIndexBuffer(cmd, o.buffer, indices, VK_INDEX_TYPE_UINT16);
    vkCmdDrawIndexed(cmd, d.indices.size(), 1, 0, d.base, 0);
    vkCmdEndRenderPass(cmd);
    return true;
}
} // namespace
GuestWindowImages::Encode guestSpriteDraw(std::shared_ptr<const GuestSpriteGeometry::Sample> draw) {
    if (!draw)
        return {};
    auto data = std::make_shared<Data>();
    data->draw = std::move(draw);
    data->shaders = guestSpriteShaders(data->draw->kind);
    if (!data->prepare())
        return {};
    auto objects = std::make_shared<DrawObjects>();
    return [data, objects](const Target &target) { return !objects->dev && encode(target, *data, *objects); };
}
} // namespace pjdv
