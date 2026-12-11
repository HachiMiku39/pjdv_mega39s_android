#pragma once
// Test-only Vulkan pipeline state shared by the desktop CLI and Android instrumentation.
#include <vulkan/vulkan.h>

#include <algorithm>
#include <array>
#include <cstring>
#include <cstdio>
#include <fstream>
#include <stdexcept>
#include <string>
#include <vector>

static void check(VkResult result, const char* operation) {
    if (result != VK_SUCCESS) {
        throw std::runtime_error(std::string(operation) + " returned " + std::to_string(result));
    }
}

#include "draw.hpp"

enum class Material { Sprite, Skin, TitleAtlas, TitleMovie, TitleTwoUv };


struct Probe {
    VkPhysicalDevice gpuHandle{};
    uint32_t graphicsFamily{};
    VkInstance instance{};
    VkDevice device{};
    VkShaderModule vertex{}, fragment{};
    VkDescriptorSetLayout vsLayout{}, psLayout{};
    VkPipelineLayout pipelineLayout{};
    VkRenderPass pass{};
    VkPipelineCache cache{};
    VkPipeline pipeline{};

    ~Probe() {
        if (device) {
            if (pipeline) vkDestroyPipeline(device, pipeline, nullptr);
            if (cache) vkDestroyPipelineCache(device, cache, nullptr);
            if (pass) vkDestroyRenderPass(device, pass, nullptr);
            if (pipelineLayout) vkDestroyPipelineLayout(device, pipelineLayout, nullptr);
            if (vsLayout) vkDestroyDescriptorSetLayout(device, vsLayout, nullptr);
            if (psLayout) vkDestroyDescriptorSetLayout(device, psLayout, nullptr);
            if (vertex) vkDestroyShaderModule(device, vertex, nullptr);
            if (fragment) vkDestroyShaderModule(device, fragment, nullptr);
            vkDestroyDevice(device, nullptr);
        }
        if (instance) vkDestroyInstance(instance, nullptr);
    }

    void openDevice(bool softwareReference = false,bool enableBC = false) {
        VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
        app.pApplicationName = "PJDV material pipeline QA";
        app.apiVersion = VK_API_VERSION_1_1;
        VkInstanceCreateInfo ci{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
        ci.pApplicationInfo = &app;
        check(vkCreateInstance(&ci, nullptr, &instance), "vkCreateInstance");
        uint32_t count = 0;
        check(vkEnumeratePhysicalDevices(instance, &count, nullptr), "enumerate GPUs");
        std::vector<VkPhysicalDevice> gpus(count);
        check(vkEnumeratePhysicalDevices(instance, &count, gpus.data()), "read GPUs");
        for (auto gpu : gpus) {
            VkPhysicalDeviceProperties props{};
            vkGetPhysicalDeviceProperties(gpu, &props);
            VkPhysicalDeviceFeatures features{},enabled{};
            vkGetPhysicalDeviceFeatures(gpu,&features);
            if (enableBC && !features.textureCompressionBC) continue;
            enabled.textureCompressionBC=enableBC;
            if (props.apiVersion < VK_API_VERSION_1_1 || (!softwareReference && props.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU))
                continue;
            uint32_t n = 0;
            vkGetPhysicalDeviceQueueFamilyProperties(gpu, &n, nullptr);
            std::vector<VkQueueFamilyProperties> queues(n);
            vkGetPhysicalDeviceQueueFamilyProperties(gpu, &n, queues.data());
            for (uint32_t i = 0; i < n; ++i) {
                if (!(queues[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) || !queues[i].queueCount) continue;
                float priority = 1;
                VkDeviceQueueCreateInfo queue{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
                queue.queueFamilyIndex = i;
                queue.queueCount = 1;
                queue.pQueuePriorities = &priority;
                VkDeviceCreateInfo dev{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
                dev.pEnabledFeatures=&enabled;
                dev.queueCreateInfoCount = 1;
                dev.pQueueCreateInfos = &queue;
                check(vkCreateDevice(gpu, &dev, nullptr, &device), "vkCreateDevice");
                gpuHandle = gpu;
                graphicsFamily = i;
                std::printf("gpu=%s driver=%u Vulkan=%u.%u.%u shaderFloat64=%u maxUBO=%u\n",
                        props.deviceName, props.driverVersion, VK_VERSION_MAJOR(props.apiVersion),
                        VK_VERSION_MINOR(props.apiVersion), VK_VERSION_PATCH(props.apiVersion),
                        features.shaderFloat64, props.limits.maxUniformBufferRange);
                return;
            }
        }
        throw std::runtime_error("No hardware Vulkan 1.1 graphics device");
    }

    VkShaderModule load(const char* path) {
        std::ifstream stream(path, std::ios::binary | std::ios::ate);
        auto bytes = stream.tellg();
        if (bytes < 20 || bytes > 1024 * 1024 || bytes % 4 != 0)
            throw std::runtime_error("Invalid module length");
        std::vector<uint32_t> code(static_cast<size_t>(bytes) / 4);
        stream.seekg(0);
        if (!stream.read(reinterpret_cast<char*>(code.data()), bytes))
            throw std::runtime_error("Cannot read module");
        VkShaderModuleCreateInfo ci{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
        ci.codeSize = static_cast<size_t>(bytes);
        ci.pCode = code.data();
        VkShaderModule module{};
        check(vkCreateShaderModule(device, &ci, nullptr, &module), "vkCreateShaderModule");
        return module;
    }

    VkDescriptorSetLayout layout(VkShaderStageFlagBits stage, const std::vector<VkDescriptorType>& types) {
        std::vector<VkDescriptorSetLayoutBinding> bindings;
        for (auto type : types) {
            bindings.push_back({static_cast<uint32_t>(bindings.size()), type, 1, stage, nullptr});
        }
        VkDescriptorSetLayoutCreateInfo ci{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
        ci.bindingCount = bindings.size();
        ci.pBindings = bindings.data();
        VkDescriptorSetLayout result{};
        check(vkCreateDescriptorSetLayout(device, &ci, nullptr, &result), "vkCreateDescriptorSetLayout");
        return result;
    }

    size_t compile(const char* vs, const char* ps, Material material = Material::Sprite) {
        const bool skin = material == Material::Skin;
        const bool title = material==Material::TitleAtlas || material==Material::TitleMovie || material==Material::TitleTwoUv;
        const bool dual=material==Material::TitleTwoUv;
        const uint32_t sampled=skin?10u:dual?3u:material==Material::TitleMovie?2u:1u;
        vertex = load(vs);
        fragment = load(ps);
        auto uniform = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
        auto sampler = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        std::vector<VkDescriptorType> vert(skin ? 7 : 2, uniform);
        std::vector<VkDescriptorType> frag(skin ? 16 : dual ? 6 : sampled+2, uniform);
        if (skin) vert[2] = sampler;
        std::fill(frag.begin() + 1, frag.begin() + 1 + sampled, sampler);
        vsLayout = layout(VK_SHADER_STAGE_VERTEX_BIT, vert);
        psLayout = layout(VK_SHADER_STAGE_FRAGMENT_BIT, frag);
        VkDescriptorSetLayout sets[]{vsLayout, psLayout};
        VkPipelineLayoutCreateInfo lc{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
        lc.setLayoutCount = 2;
        lc.pSetLayouts = sets;
        check(vkCreatePipelineLayout(device, &lc, nullptr, &pipelineLayout), "vkCreatePipelineLayout");

        VkAttachmentDescription color{};
        color.format = skin ? VK_FORMAT_R16G16B16A16_SFLOAT : VK_FORMAT_R8G8B8A8_UNORM;
        color.samples = VK_SAMPLE_COUNT_1_BIT;
        color.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
        color.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
        color.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
        color.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
        color.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        color.finalLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
        std::array<VkAttachmentDescription, 3> attachments{color, color, color};
        attachments[2].format = VK_FORMAT_D32_SFLOAT;
        attachments[2].finalLayout = VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL;
        VkAttachmentReference colors[]{{0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL},
                                       {1, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL}};
        VkAttachmentReference depth{2, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL};
        VkSubpassDescription sub{};
        sub.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
        sub.colorAttachmentCount = skin ? 2 : 1;
        sub.pColorAttachments = colors;
        if (skin) sub.pDepthStencilAttachment = &depth;
        VkRenderPassCreateInfo rc{VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO};
        rc.attachmentCount = skin ? 3 : 1;
        rc.pAttachments = attachments.data();
        rc.subpassCount = 1;
        rc.pSubpasses = &sub;
        check(vkCreateRenderPass(device, &rc, nullptr, &pass), "vkCreateRenderPass");

        VkPipelineShaderStageCreateInfo shader[2]{};
        for (auto& stage : shader) {
            stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
            stage.pName = "main";
        }
        shader[0].stage = VK_SHADER_STAGE_VERTEX_BIT;
        shader[0].module = vertex;
        shader[1].stage = VK_SHADER_STAGE_FRAGMENT_BIT;
        shader[1].module = fragment;
        std::vector<VkVertexInputBindingDescription> bindings{{0, 32, VK_VERTEX_INPUT_RATE_VERTEX}};
        std::vector<VkVertexInputAttributeDescription> attributes{
            {0, 0, VK_FORMAT_R32G32B32A32_SFLOAT, 0}, {1, 0, VK_FORMAT_R32G32B32A32_SFLOAT, 16}};
        if (skin) {
            // Captured stride, offsets and viewport from Ghost Rule F4303. The log prints
            // only attributes 0–5. Slots 6/7 use explicit float4 inputs solely for linkage.
            bindings = {{0, 80, VK_VERTEX_INPUT_RATE_VERTEX}, {1, 0, VK_VERTEX_INPUT_RATE_VERTEX}};
            attributes = {{0, 0, VK_FORMAT_R32G32B32_SFLOAT, 0}, {1, 0, VK_FORMAT_R32G32B32_SFLOAT, 12},
                          {3, 0, VK_FORMAT_R32G32_SFLOAT, 40}, {5, 0, VK_FORMAT_R32G32B32A32_SFLOAT, 24},
                          {6, 1, VK_FORMAT_R32G32B32A32_SFLOAT, 0}, {7, 1, VK_FORMAT_R32G32B32A32_SFLOAT, 16}};
        }
        if (title) {
            bindings={{0,dual?32u:24u,VK_VERTEX_INPUT_RATE_VERTEX}};
            attributes={{0,0,VK_FORMAT_R32G32B32_SFLOAT,0},{1,0,VK_FORMAT_R8G8B8A8_UINT,12},{2,0,VK_FORMAT_R32G32_SFLOAT,16}};
            if(dual)attributes.push_back({3,0,VK_FORMAT_R32G32_SFLOAT,24});
        }
        VkPipelineVertexInputStateCreateInfo vi{VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO};
        vi.vertexBindingDescriptionCount = bindings.size();
        vi.pVertexBindingDescriptions = bindings.data();
        vi.vertexAttributeDescriptionCount = attributes.size();
        vi.pVertexAttributeDescriptions = attributes.data();
        VkPipelineInputAssemblyStateCreateInfo ia{VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO};
        ia.topology = skin ? VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP : VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
        VkExtent2D extent{skin || title ? 1280u : Draw::edge, skin || title ? 720u : Draw::edge};
        VkViewport vp{0, 0, static_cast<float>(extent.width), static_cast<float>(extent.height), 0, 1};
        VkRect2D sc{{0,0}, extent};
        VkPipelineViewportStateCreateInfo view{VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO};
        view.viewportCount = view.scissorCount = 1;
        view.pViewports = &vp;
        view.pScissors = &sc;
        VkPipelineRasterizationStateCreateInfo raster{VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO};
        raster.polygonMode = VK_POLYGON_MODE_FILL;
        raster.lineWidth = 1;
        if (skin) raster.cullMode = VK_CULL_MODE_BACK_BIT;
        VkPipelineDepthStencilStateCreateInfo depthState{VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO};
        depthState.depthTestEnable = depthState.depthWriteEnable = skin;
        depthState.depthCompareOp = VK_COMPARE_OP_GREATER_OR_EQUAL;
        VkPipelineMultisampleStateCreateInfo ms{VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO};
        ms.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;
        VkPipelineColorBlendAttachmentState attachment{};
        attachment.colorWriteMask = 0xf;
        VkPipelineColorBlendStateCreateInfo blend{VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO};
        VkPipelineColorBlendAttachmentState writeMasks[]{attachment, attachment};
        blend.attachmentCount = skin ? 2 : 1;
        blend.pAttachments = writeMasks;
        VkPipelineCacheCreateInfo cc{VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO};
        check(vkCreatePipelineCache(device, &cc, nullptr, &cache), "vkCreatePipelineCache");
        VkGraphicsPipelineCreateInfo pipelineCI{VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO};
        pipelineCI.stageCount = 2;
        pipelineCI.pStages = shader;
        pipelineCI.pVertexInputState = &vi;
        pipelineCI.pInputAssemblyState = &ia;
        pipelineCI.pViewportState = &view;
        pipelineCI.pRasterizationState = &raster;
        pipelineCI.pMultisampleState = &ms;
        pipelineCI.pColorBlendState = &blend;
        pipelineCI.pDepthStencilState = skin ? &depthState : nullptr;
        pipelineCI.layout = pipelineLayout;
        pipelineCI.renderPass = pass;
        check(vkCreateGraphicsPipelines(device, cache, 1, &pipelineCI, nullptr, &pipeline),
                "vkCreateGraphicsPipelines");
        size_t bytes = 0;
        check(vkGetPipelineCacheData(device, cache, &bytes, nullptr), "vkGetPipelineCacheData");
        std::printf("%s VS+PS: vkCreateGraphicsPipelines=VK_SUCCESS cacheBytes=%zu\n",
                skin ? "skin_defaults" : dual ? "sprite_pct2" : material==Material::TitleMovie ? "sprite_pct_movie" : title ? "sprite_pctdn" : "sprite_pc",bytes);
        return bytes;
    }
};
